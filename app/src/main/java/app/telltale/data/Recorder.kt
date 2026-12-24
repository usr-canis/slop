package app.telltale.data

import app.telltale.data.db.SampleEntity
import app.telltale.data.db.SessionEntity
import app.telltale.data.db.TelltaleDao
import app.telltale.model.FieldReading
import app.telltale.model.Fields
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

/**
 * Downsampling rule, kept pure for unit tests. A reading is stored if
 * - its status changed, so gaps ("unavailable", "no permission") show up in the recording,
 * - enough time passed since the last stored one for that key (measurements), or
 * - the text changed (text-only fields).
 */
class Downsampler(@Volatile var intervalMs: Long) {
    private val last = HashMap<String, FieldReading>()

    fun accept(r: FieldReading): Boolean {
        val prev = last[r.key]
        val ok = when {
            prev == null || prev.status != r.status -> true
            // A location without speed has no number, but it is still a measurement.
            r.numeric != null || r.values != null -> abs(r.timestampMillis - prev.timestampMillis) >= intervalMs
            else -> r.text != prev.text
        }
        if (ok) last[r.key] = r
        return ok
    }

    fun reset() = last.clear()
}

/** Keeps a session log (always) and records samples (only when recording is on). */
class Recorder(
    private val scope: CoroutineScope,
    private val repo: CarDataRepository,
    private val dao: TelltaleDao,
    private val settingsFlow: Flow<AppSettings>,
) {
    constructor(scope: CoroutineScope, repo: CarDataRepository, dao: TelltaleDao, store: SettingsStore) : this(scope, repo, dao, store.settings)

    // Everything below is guarded by [lock].
    private var settings = AppSettings(recording = false)
    private var sessionId: Long? = null
    private val buffer = ArrayList<SampleEntity>()
    private val lock = Mutex()
    private val sampler = Downsampler(1000)

    fun start() {
        scope.launch {
            settingsFlow.collect {
                lock.withLock {
                    val turnedOn = it.recording && !settings.recording
                    settings = it; sampler.intervalMs = it.sampleIntervalMs
                    if (turnedOn) recordCurrent()
                }
                if (it.retentionDays > 0) dao.deleteOlderThan(System.currentTimeMillis() - it.retentionDays * 86_400_000L)
            }
        }
        scope.launch {
            dao.closeDangling() // first, so that it can never close the session started below
            combine(repo.session, repo.carNearby, ::loggingActive).distinctUntilChanged().collect { active ->
                lock.withLock {
                    if (active && sessionId == null) {
                        beginLocked()
                    } else if (!active && sessionId != null) {
                        flushLocked()
                        dao.endSession(sessionId!!, System.currentTimeMillis())
                        sessionId = null
                    }
                }
            }
        }
        scope.launch { repo.updates.collect { r -> lock.withLock { recordLocked(r) } } }
        scope.launch { while (true) { delay(2000); flush() } }
    }

    /** Writes buffered samples, so that an export includes the last seconds. */
    suspend fun flush() = lock.withLock { flushLocked() }

    /** Deletes every session. If a car is connected, a new session starts so that logging goes on. */
    suspend fun deleteAll() = lock.withLock {
        buffer.clear()
        dao.deleteAll()
        if (sessionId != null) { sessionId = null; beginLocked() }
    }

    private suspend fun beginLocked() {
        sampler.reset()
        val type = if (repo.session.value == SessionState.ACTIVE) repo.connection.value.label else "Bluetooth (phone data)"
        sessionId = dao.insertSession(SessionEntity(startedAt = System.currentTimeMillis(), connectionType = type))
        recordCurrent()
    }

    /** Values such as make, fuel type or units arrive once: take what is already known when recording begins. */
    private suspend fun recordCurrent() = repo.fields.value.values.forEach { recordLocked(it) }

    private suspend fun recordLocked(r: FieldReading) {
        val id = sessionId ?: return
        when (r.key) {
            Fields.MAKE, Fields.MODEL_NAME, Fields.YEAR -> {
                val f = repo.fields.value
                dao.setModel(id, f[Fields.MAKE]?.text, f[Fields.MODEL_NAME]?.text, f[Fields.YEAR]?.numeric?.toInt())
            }
            Fields.HOST_PACKAGE, Fields.HOST_API -> {
                val f = repo.fields.value
                dao.setHost(id, f[Fields.HOST_PACKAGE]?.text, f[Fields.HOST_API]?.numeric?.toInt(), repo.connection.value.label)
            }
        }
        if (!settings.recording || !sampler.accept(r)) return
        buffer += SampleEntity(sessionId = id, t = r.timestampMillis, key = r.key, value = r.numeric, text = r.text, status = r.status.name)
        if (buffer.size >= 500) flushLocked()
    }

    private suspend fun flushLocked() {
        if (buffer.isEmpty()) return
        val copy = ArrayList(buffer); buffer.clear()
        dao.insertSamples(copy)
    }
}
