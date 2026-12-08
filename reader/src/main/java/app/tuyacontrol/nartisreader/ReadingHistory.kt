package app.tuyacontrol.nartisreader

import android.content.Context
import org.json.JSONObject
import java.io.File

/** История показаний в файле JSONL. Храним примерно 4 месяца, потом обрезаем. */
class ReadingHistory(context: Context) {

    private val file = File(context.applicationContext.filesDir, "readings.jsonl")
    private val lock = Any()

    fun append(record: ReadingRecord) {
        synchronized(lock) {
            try {
                file.appendText(record.toJson().toString() + "\n")
                if (file.length() > 512 * 1024) trimLocked()
            } catch (e: Exception) {
                ReaderLog.e("Не удалось сохранить показание", e)
            }
        }
    }

    fun all(): List<ReadingRecord> = synchronized(lock) {
        if (!file.exists()) return emptyList()
        try {
            file.readLines().mapNotNull { line ->
                if (line.isBlank()) null
                else try {
                    ReadingRecord.fromJson(JSONObject(line))
                } catch (_: Exception) {
                    null
                }
            }
        } catch (e: Exception) {
            ReaderLog.e("Не удалось прочитать историю", e)
            emptyList()
        }
    }

    fun last(): ReadingRecord? = all().lastOrNull()

    private fun trimLocked() {
        val cutoff = System.currentTimeMillis() - 120L * 24 * 60 * 60 * 1000
        val kept = file.readLines().filter { line ->
            try {
                JSONObject(line).optLong("time") >= cutoff
            } catch (_: Exception) {
                false
            }
        }.takeLast(10_000)
        file.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
    }
}
