package app.tuyacontrol.nartisreader

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Небольшой журнал на телефоне: последние 500 строк, видно на экране и можно скопировать. */
object ReaderLog {

    private const val FILE_NAME = "reader.log"
    private const val MAX_LINES = 500
    private const val MAX_FILE_BYTES = 200_000L
    private const val TAG = "NartisReader"

    private val lock = Any()

    @Volatile
    private var file: File? = null

    fun init(context: Context) {
        if (file == null) {
            synchronized(lock) {
                if (file == null) file = File(context.applicationContext.filesDir, FILE_NAME)
            }
        }
    }

    fun i(message: String) = write("I", message, null)

    fun e(message: String, error: Throwable? = null) = write("E", message, error)

    private fun write(level: String, message: String, error: Throwable?) {
        val line = buildString {
            append(SimpleDateFormat("dd.MM HH:mm:ss", Locale.ROOT).format(Date()))
            append(' ').append(level).append(' ')
            append(message.take(600))
            if (error != null) {
                append(": ").append(error.javaClass.simpleName)
                error.message?.take(300)?.let { append(' ').append(it) }
            }
        }
        synchronized(lock) {
            val f = file ?: return
            try {
                f.appendText(line + "\n")
                if (f.length() > MAX_FILE_BYTES) trimLocked(f)
            } catch (_: Exception) {
                // журнал не должен ронять службу
            }
        }
        Log.println(if (level == "E") Log.ERROR else Log.INFO, TAG, message)
    }

    private fun trimLocked(f: File) {
        val kept = f.readLines().takeLast(MAX_LINES)
        f.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
    }

    fun tail(lines: Int = 80): String = synchronized(lock) {
        val f = file ?: return ""
        if (!f.exists()) return ""
        try {
            f.readLines().takeLast(lines.coerceIn(1, MAX_LINES)).joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }

    fun clear() = synchronized(lock) {
        try {
            file?.writeText("")
        } catch (_: Exception) {
        }
    }
}
