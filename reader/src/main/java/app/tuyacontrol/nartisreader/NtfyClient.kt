package app.tuyacontrol.nartisreader

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Отправка показаний в ntfy и приём команд.
 *
 * На старом телефоне используется обычный HTTP: у Android 5.1 нет новых корневых
 * сертификатов, а ntfy.sh по HTTP работает. Телефон в Москве подписывается на тему
 * уже по HTTPS — там сертификаты современные.
 */
class NtfyClient(private val settings: Settings) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var streamCall: Call? = null

    /** Отправляет сообщение в тему показаний. Возвращает true, если ntfy принял. */
    fun publish(
        title: String,
        message: String,
        priority: Int = 2,
        tags: List<String> = emptyList(),
    ): Boolean {
        val topic = settings.dataTopic.trim()
        if (topic.isBlank()) {
            ReaderLog.e("Тема ntfy для показаний не задана")
            return false
        }
        return try {
            val json = JSONObject()
                .put("topic", topic)
                .put("title", title)
                .put("message", message)
                .put("priority", priority.coerceIn(1, 5))
            if (tags.isNotEmpty()) json.put("tags", JSONArray(tags))
            val body = json.toString().toRequestBody(JSON)
            val request = Request.Builder()
                .url("${settings.normalizedBaseUrl()}/")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    ReaderLog.e("ntfy ответил ${response.code} (тема ${mask(topic)})")
                    false
                } else {
                    true
                }
            }
        } catch (e: Exception) {
            ReaderLog.e("Не удалось отправить в ntfy (тема ${mask(topic)}): ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Держит поток сообщений из темы команд. ntfy отдаёт по одному JSON в строке;
     * при обрыве соединение переоткрывается с последнего id.
     */
    fun streamCommands(running: () -> Boolean, onCommand: (String) -> Unit) {
        val topic = settings.cmdTopic.trim()
        if (topic.isBlank()) return
        val base = settings.normalizedBaseUrl()
        var since = settings.lastCmdId.trim()
            .ifBlank { ((System.currentTimeMillis() / 1000) - 30).toString() }
        var failures = 0
        while (running()) {
            try {
                val url = "$base/$topic/json?since=${encode(since)}"
                val call = client.newBuilder()
                    .readTimeout(90, TimeUnit.SECONDS)
                    .build()
                    .newCall(Request.Builder().url(url).build())
                streamCall = call
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        ReaderLog.e("Команды: ntfy ответил ${response.code} (тема ${mask(topic)})")
                        throw IOException("HTTP ${response.code}")
                    }
                    val source = response.body?.source() ?: throw IOException("пустой ответ")
                    while (running()) {
                        val line = source.readUtf8Line() ?: break
                        val obj = try {
                            JSONObject(line)
                        } catch (_: Exception) {
                            continue
                        }
                        when (obj.optString("event")) {
                            "message" -> {
                                val id = obj.optString("id")
                                if (id.isNotBlank()) {
                                    since = id
                                    settings.lastCmdId = id
                                }
                                val text = obj.optString("message").trim()
                                if (text.isNotEmpty()) onCommand(text)
                            }
                            "keepalive", "open" -> Unit
                        }
                    }
                    failures = 0
                    // Сервер закрыл поток штатно — не долбим его в цикле
                    if (running()) sleep(1_000)
                }
            } catch (e: Exception) {
                if (!running()) break
                failures++
                ReaderLog.e("Команды: связь с ntfy потеряна (тема ${mask(topic)}): ${e.javaClass.simpleName}")
                sleep(minOf(60_000L, 5_000L * failures))
            } finally {
                streamCall = null
            }
        }
    }

    fun stopStream() {
        streamCall?.cancel()
        streamCall = null
    }

    fun stop() {
        stopStream()
        client.dispatcher.cancelAll()
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun mask(topic: String): String = if (topic.length <= 8) "…" else topic.take(8) + "…"

        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

        private fun sleep(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
            }
        }
    }
}
