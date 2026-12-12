package app.tuyacontrol.nartis

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Показания счётчика, которые читалка на J1 публикует в тему ntfy.
 * Бесплатный ntfy хранит историю 12 часов, поэтому опрос раз в 6 часов
 * не теряет сообщения; при открытии экрана история запрашивается сразу.
 */
object NtfyNartis {

    private const val HOST = "https://ntfy.sh"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Забирает сообщения темы за последние [sinceHours] часов. */
    fun fetch(topic: String, sinceHours: Int = 12): List<NartisSnapshot> {
        // Принимаем и голое имя темы, и адрес вида https://ntfy.sh/<тема>
        val clean = topic.trim().trim('/').substringAfterLast('/')
        if (clean.isBlank()) throw IOException("не указана тема ntfy")
        val url = "$HOST/$clean/json?poll=1&since=${sinceHours}h"
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("ntfy ответил ${response.code}")
            return parse(response.body?.string().orEmpty())
        }
    }

    /**
     * Разбирает поток JSON-событий ntfy. Берутся только сообщения с заголовком
     * «Счётчик: …»; сводки, ответы на «статус» и команды пропускаются.
     * Время — момент публикации (поле time), чтобы не зависеть от часов J1.
     */
    fun parse(body: String): List<NartisSnapshot> {
        val result = sortedMapOf<Long, NartisSnapshot>()
        body.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val event = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
            if (event.optString("event") != "message") return@forEach
            val title = event.optString("title")
            if (!title.startsWith("Счётчик:")) return@forEach
            val total = number(title.removePrefix("Счётчик:")) ?: return@forEach
            val seconds = event.optLong("time", 0L)
            if (seconds <= 0L) return@forEach
            val tariffs = tariffs(event.optString("message"))
            val time = seconds * 1000L
            result[time] = NartisSnapshot(
                time = time,
                total = total,
                t1 = tariffs[1],
                t2 = tariffs[2],
                t3 = tariffs[3],
            )
        }
        return result.values.toList()
    }

    /** «Т1 12 345,67 · Т2 — · Т3 8,00» → {1: 12345.67, 2: null, 3: 8.0}. */
    private fun tariffs(message: String): Map<Int, Double?> {
        val result = mutableMapOf<Int, Double?>()
        message.lineSequence()
            .firstOrNull { it.trimStart().startsWith("Т1") }
            ?.split("·")
            ?.forEach { part ->
                val text = part.trim()
                if (text.length < 3 || text[0] != 'Т') return@forEach
                val index = text[1].digitToIntOrNull() ?: return@forEach
                if (index !in 1..3) return@forEach
                result[index] = number(text.substring(2))
            }
        return result
    }

    /** Русское число: «12 345,67», «—», с обычными и неразрывными пробелами. */
    private fun number(text: String): Double? {
        val cleaned = text
            .replace('\u00A0', ' ')
            .replace('\u202F', ' ')
            .replace(" ", "")
            .replace("кВт·ч", "")
            .replace(',', '.')
            .trim()
        if (cleaned.isEmpty() || cleaned == "—" || cleaned == "-") return null
        return cleaned.toDoubleOrNull()
    }
}
