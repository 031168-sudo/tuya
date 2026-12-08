package app.tuyacontrol.nartisreader

import android.content.Context
import java.security.SecureRandom

/**
 * Настройки читалки счётчика. Хранятся в обычных SharedPreferences:
 * секретов, кроме темы ntfy, здесь нет, а телефон выделен под счётчик.
 */
class Settings(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var serial: String
        get() = prefs.getString(KEY_SERIAL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SERIAL, value.trim()).apply()

    var deviceAddress: String
        get() = prefs.getString(KEY_DEVICE_ADDRESS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_ADDRESS, value.trim()).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()

    var pin: String
        get() = prefs.getString(KEY_PIN, "123456").orEmpty()
        set(value) = prefs.edit().putString(KEY_PIN, value.trim()).apply()

    var password: String
        get() = prefs.getString(KEY_PASSWORD, "00000001").orEmpty()
        set(value) = prefs.edit().putString(KEY_PASSWORD, value.trim()).apply()

    var intervalMin: Int
        get() = prefs.getInt(KEY_INTERVAL, 30).coerceIn(5, 240)
        set(value) = prefs.edit().putInt(KEY_INTERVAL, value.coerceIn(5, 240)).apply()

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL).orEmpty()
        set(value) = prefs.edit().putString(KEY_BASE_URL, value.trim()).apply()

    var dataTopic: String
        get() = prefs.getString(KEY_DATA_TOPIC, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DATA_TOPIC, value.trim()).apply()

    var cmdTopic: String
        get() = prefs.getString(KEY_CMD_TOPIC, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CMD_TOPIC, value.trim()).apply()

    var priority: Int
        get() = prefs.getInt(KEY_PRIORITY, 2).coerceIn(1, 5)
        set(value) = prefs.edit().putInt(KEY_PRIORITY, value.coerceIn(1, 5)).apply()

    var sendEvery: Boolean
        get() = prefs.getBoolean(KEY_SEND_EVERY, true)
        set(value) = prefs.edit().putBoolean(KEY_SEND_EVERY, value).apply()

    var dailySummary: Boolean
        get() = prefs.getBoolean(KEY_DAILY_SUMMARY, true)
        set(value) = prefs.edit().putBoolean(KEY_DAILY_SUMMARY, value).apply()

    var alerts: Boolean
        get() = prefs.getBoolean(KEY_ALERTS, true)
        set(value) = prefs.edit().putBoolean(KEY_ALERTS, value).apply()

    var serviceEnabled: Boolean
        get() = prefs.getBoolean(KEY_SERVICE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SERVICE_ENABLED, value).apply()

    var lastReadAt: Long
        get() = prefs.getLong(KEY_LAST_READ_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_READ_AT, value).apply()

    var nextReadAt: Long
        get() = prefs.getLong(KEY_NEXT_READ_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_NEXT_READ_AT, value).apply()

    var lastReadingText: String
        get() = prefs.getString(KEY_LAST_READING_TEXT, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_READING_TEXT, value).apply()

    var lastError: String
        get() = prefs.getString(KEY_LAST_ERROR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_ERROR, value).apply()

    var failCount: Int
        get() = prefs.getInt(KEY_FAIL_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_FAIL_COUNT, value).apply()

    var failNotifiedAt: Long
        get() = prefs.getLong(KEY_FAIL_NOTIFIED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_FAIL_NOTIFIED_AT, value).apply()

    var lastDailyDate: String
        get() = prefs.getString(KEY_LAST_DAILY_DATE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_DAILY_DATE, value).apply()

    var lastCmdId: String
        get() = prefs.getString(KEY_LAST_CMD_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_CMD_ID, value).apply()

    fun isConfigured(): Boolean =
        (deviceAddress.isNotBlank() || serial.isNotBlank()) &&
            dataTopic.isNotBlank() &&
            baseUrl.isNotBlank()

    fun normalizedBaseUrl(): String {
        var url = baseUrl.trim().ifBlank { DEFAULT_BASE_URL }
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            url = "http://$url"
        }
        return url.trimEnd('/')
    }

    /** Темы создаются один раз при первом запуске; их видно и можно скопировать. */
    fun ensureTopics() {
        if (dataTopic.isBlank()) dataTopic = newDataTopic()
        if (cmdTopic.isBlank()) cmdTopic = newCmdTopic()
    }

    fun regenerateTopics() {
        dataTopic = newDataTopic()
        cmdTopic = newCmdTopic()
        lastCmdId = ""
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://ntfy.sh"

        private const val PREFS = "reader"
        private const val KEY_SERIAL = "serial"
        private const val KEY_DEVICE_ADDRESS = "device_address"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PIN = "pin"
        private const val KEY_PASSWORD = "password"
        private const val KEY_INTERVAL = "interval_min"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_DATA_TOPIC = "data_topic"
        private const val KEY_CMD_TOPIC = "cmd_topic"
        private const val KEY_PRIORITY = "priority"
        private const val KEY_SEND_EVERY = "send_every"
        private const val KEY_DAILY_SUMMARY = "daily_summary"
        private const val KEY_ALERTS = "alerts"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_LAST_READ_AT = "last_read_at"
        private const val KEY_NEXT_READ_AT = "next_read_at"
        private const val KEY_LAST_READING_TEXT = "last_reading_text"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_FAIL_COUNT = "fail_count"
        private const val KEY_FAIL_NOTIFIED_AT = "fail_notified_at"
        private const val KEY_LAST_DAILY_DATE = "last_daily_date"
        private const val KEY_LAST_CMD_ID = "last_cmd_id"

        private const val CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
        private val random = SecureRandom()

        fun randomSuffix(length: Int = 12): String = buildString(length) {
            repeat(length) { append(CHARS[random.nextInt(CHARS.length)]) }
        }

        fun newDataTopic(): String = "nartis-" + randomSuffix()

        fun newCmdTopic(): String = "nartis-cmd-" + randomSuffix()

        /** ntfy разрешает латиницу, цифры, дефис и подчёркивание. */
        fun validTopic(topic: String): Boolean = topic.matches(Regex("[A-Za-z0-9_-]{1,64}"))
    }
}
