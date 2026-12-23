package app.telltale.data

import app.telltale.data.db.SampleEntity
import app.telltale.data.db.SessionEntity
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream
import java.time.Instant

@Serializable
data class ExportSample(val t: Long, val key: String, val value: Double? = null, val text: String? = null, val status: String)

@Serializable
data class ExportSession(
    val startedAt: Long, val endedAt: Long? = null, val make: String? = null, val model: String? = null,
    val year: Int? = null, val connectionType: String? = null, val hostPackage: String? = null,
    val carApiLevel: Int? = null, val samples: List<ExportSample> = emptyList(),
)

@Serializable
data class ExportFile(val format: String = FORMAT, val version: Int = 1, val exportedAt: Long, val sessions: List<ExportSession>) {
    companion object { const val FORMAT = "telltale-export" }
}

/** Loads the samples of a session whose id is greater than [after], in order; empty at the end. */
fun interface SamplePage { suspend fun load(session: Long, after: Long): List<SampleEntity> }

/** Export/import logic without Android, covered by unit tests. Exports are written page by page to keep memory use flat. */
@OptIn(ExperimentalSerializationApi::class) // decodeFromStream
object ExportFormat {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    suspend fun writeJson(out: Appendable, sessions: List<SessionEntity>, now: Long = System.currentTimeMillis(), page: SamplePage) {
        // "sessions" and "samples" come last in their objects, so an empty one is opened up and filled in.
        out.append(json.encodeToString(ExportFile(exportedAt = now, sessions = emptyList())).removeSuffix("]}"))
        sessions.forEachIndexed { i, s ->
            if (i > 0) out.append(',')
            val head = ExportSession(s.startedAt, s.endedAt, s.make, s.model, s.year, s.connectionType, s.hostPackage, s.carApiLevel)
            out.append('\n').append(json.encodeToString(head).removeSuffix("]}"))
            var first = true
            page.forEachSample(s) {
                out.append(if (first) "\n" else ",\n"); first = false
                out.append(json.encodeToString(ExportSample(it.t, it.key, it.value?.takeIf(Double::isFinite), it.text, it.status)))
            }
            out.append("]}")
        }
        out.append("]}\n")
    }

    fun fromJson(input: InputStream): ExportFile = check(json.decodeFromStream(ExportFile.serializer(), input))
    fun fromJson(text: String): ExportFile = check(json.decodeFromString(ExportFile.serializer(), text))

    private fun check(f: ExportFile): ExportFile {
        require(f.format == ExportFile.FORMAT) { "Not a Telltale export file" }
        return f
    }

    /** A session exported while it was running ends at its last sample. */
    fun toEntities(s: ExportSession): Pair<SessionEntity, List<SampleEntity>> =
        SessionEntity(0, s.startedAt, s.endedAt ?: maxOf(s.startedAt, s.samples.maxOfOrNull { it.t } ?: 0), s.make, s.model, s.year,
            s.connectionType, s.hostPackage, s.carApiLevel) to
            s.samples.map { SampleEntity(0, 0, it.t, it.key, it.value, it.text, it.status) }

    const val CSV_HEADER = "session_start,timestamp_iso,timestamp_ms,key,value,text,status"

    suspend fun writeCsv(out: Appendable, sessions: List<SessionEntity>, page: SamplePage) {
        out.append(CSV_HEADER).append('\n')
        for (s in sessions) page.forEachSample(s) { x ->
            out.append(Instant.ofEpochMilli(s.startedAt).toString()).append(',')
            out.append(Instant.ofEpochMilli(x.t).toString()).append(',')
            out.append(x.t.toString()).append(',')
            out.append(csv(x.key)).append(',')
            out.append(x.value?.toString() ?: "").append(',')
            out.append(csv(x.text)).append(',')
            out.append(x.status).append('\n')
        }
    }

    private suspend fun SamplePage.forEachSample(s: SessionEntity, block: (SampleEntity) -> Unit) {
        var after = 0L
        while (true) {
            val page = load(s.id, after)
            if (page.isEmpty()) return
            page.forEach(block)
            after = page.last().id
        }
    }

    fun csv(v: String?): String {
        if (v == null) return ""
        return if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
    }
}
