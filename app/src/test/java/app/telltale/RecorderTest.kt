package app.telltale

import app.telltale.data.AppSettings
import app.telltale.data.CarDataRepository
import app.telltale.data.Downsampler
import app.telltale.data.Recorder
import app.telltale.data.SessionState
import app.telltale.data.db.SampleEntity
import app.telltale.data.db.SessionEntity
import app.telltale.data.db.SessionWithCount
import app.telltale.data.db.TelltaleDao
import app.telltale.data.db.TimePoint
import app.telltale.model.FieldReading
import app.telltale.model.FieldStatus
import app.telltale.model.Fields
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined) // everything runs at once, on the test's thread
    private val repo = CarDataRepository()
    private val dao = FakeDao()
    private val settings = MutableStateFlow(AppSettings(recording = true))
    private val recorder = Recorder(scope, repo, dao, settings).also { it.start() }

    @After fun stop() = scope.cancel()

    private fun put(key: String, status: FieldStatus, text: String? = null, n: Double? = null, t: Long) =
        repo.put(FieldReading(key, status, text, n, timestampMillis = t))
    private fun recorded(key: String) = runBlocking { recorder.flush() }.let { dao.samples.filter { it.key == key } }

    @Test fun gapsAreRecordedAndDifferFromZero() {
        repo.setSession(SessionState.ACTIVE)
        put(Fields.SPEED_RAW, FieldStatus.WAITING, t = 0)
        put(Fields.SPEED_RAW, FieldStatus.AVAILABLE, "0.00 m/s", 0.0, 100)
        put(Fields.SPEED_RAW, FieldStatus.UNAVAILABLE, t = 200)
        put(Fields.SPEED_RAW, FieldStatus.UNAVAILABLE, t = 5000)
        put(Fields.SPEED_RAW, FieldStatus.AVAILABLE, "3.00 m/s", 3.0, 5100)
        assertEquals(
            listOf("WAITING" to null, "AVAILABLE" to 0.0, "UNAVAILABLE" to null, "AVAILABLE" to 3.0),
            recorded(Fields.SPEED_RAW).map { it.status to it.value },
        )
    }

    @Test fun turningRecordingOnKeepsValuesTheCarSendsOnce() {
        settings.value = AppSettings(recording = false)
        repo.setSession(SessionState.ACTIVE)
        put(Fields.FUEL_TYPES, FieldStatus.AVAILABLE, "Electric", t = 1)
        assertTrue(recorded(Fields.FUEL_TYPES).isEmpty())
        settings.value = AppSettings(recording = true)
        assertEquals("Electric", recorded(Fields.FUEL_TYPES).single().text)
    }

    @Test fun deletingEverythingDuringASessionKeepsRecording() {
        repo.setSession(SessionState.ACTIVE)
        put(Fields.FUEL, FieldStatus.AVAILABLE, "50%", 50.0, 1)
        runBlocking { recorder.deleteAll() }
        put(Fields.FUEL, FieldStatus.AVAILABLE, "49%", 49.0, 5000)
        val session = dao.sessions.single()
        assertTrue(recorded(Fields.FUEL).all { it.sessionId == session.id })
        assertEquals(49.0, recorded(Fields.FUEL).last().value!!, 0.0)
        repo.setSession(SessionState.NONE)
        assertTrue(dao.sessions.single().endedAt != null)
    }

    @Test fun aNewSessionDoesNotInheritThePreviousCar() {
        repo.setSession(SessionState.ACTIVE)
        put(Fields.MAKE, FieldStatus.AVAILABLE, "Kia", t = 1)
        repo.setSession(SessionState.NONE); repo.clearLiveValues()
        assertEquals("Kia", repo.fields.value[Fields.MAKE]?.text) // still shown after the drive
        repo.setSession(SessionState.ACTIVE)
        assertNull(dao.sessions.last().make)
    }

    @Test fun phoneStatusSurvivesTheEndOfASession() {
        put(Fields.PHONE_SPEED, FieldStatus.NO_PERMISSION, t = 1)
        repo.clearLiveValues()
        assertEquals(FieldStatus.NO_PERMISSION, repo.fields.value[Fields.PHONE_SPEED]?.status)
    }

    @Test fun locationWithoutSpeedIsRateLimited() {
        val d = Downsampler(1000)
        fun at(t: Long) = FieldReading("loc", FieldStatus.AVAILABLE, "52.0, $t", null, listOf(52f, t.toFloat()), t)
        assertTrue(d.accept(at(0)))
        assertFalse(d.accept(at(500)))
        assertTrue(d.accept(at(1000)))
    }
}

/** Keeps rows in memory and, like the real table, refuses samples of a session that does not exist. */
private class FakeDao : TelltaleDao {
    val sessions = ArrayList<SessionEntity>()
    val samples = ArrayList<SampleEntity>()
    private var next = 1L
    private fun edit(id: Long, f: (SessionEntity) -> SessionEntity) = sessions.replaceAll { if (it.id == id) f(it) else it }

    override suspend fun insertSession(s: SessionEntity) = next++.also { sessions += s.copy(id = it) }
    override suspend fun insertSamples(s: List<SampleEntity>) {
        check(s.all { x -> sessions.any { it.id == x.sessionId } }) { "FOREIGN KEY constraint failed" }
        samples += s
    }
    override suspend fun endSession(id: Long, end: Long) = edit(id) { it.copy(endedAt = end) }
    override suspend fun closeDangling() = Unit
    override suspend fun setModel(id: Long, make: String?, model: String?, year: Int?) = edit(id) { it.copy(make = make, model = model, year = year) }
    override suspend fun setHost(id: Long, pkg: String?, api: Int?, conn: String?) = edit(id) { it.copy(hostPackage = pkg, carApiLevel = api, connectionType = conn) }
    override fun sessions(): Flow<List<SessionWithCount>> = flowOf(emptyList())
    override suspend fun allSessions() = sessions.toList()
    override suspend fun countStartedAt(startedAt: Long) = sessions.count { it.startedAt == startedAt }
    override suspend fun samplesAfter(id: Long, after: Long, limit: Int) = samples.filter { it.sessionId == id && it.id > after }.take(limit)
    override fun series(key: String, since: Long): Flow<List<TimePoint>> = flowOf(emptyList())
    override fun lastValue(keys: List<String>): Flow<Double?> = flowOf(null)
    override suspend fun deleteOlderThan(cutoff: Long) = Unit
    override suspend fun deleteAll() { sessions.clear(); samples.clear() }
}
