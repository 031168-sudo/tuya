package app.tuyacontrol.nartisreader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import app.tuyacontrol.nartis.MeterReading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.LocalDate
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Служба читалки: раз в N минут будит счётчик, читает показания и отправляет в ntfy.
 * Между чтениями висит foreground-уведомление; будильник поднимает службу, если её выгрузили.
 */
class ReaderService : Service() {

    companion object {
        const val ACTION_READ = "app.tuyacontrol.nartisreader.READ"
        const val ACTION_READ_NOW = "app.tuyacontrol.nartisreader.READ_NOW"
        const val ACTION_RELOAD = "app.tuyacontrol.nartisreader.RELOAD"
        const val ACTION_STOP = "app.tuyacontrol.nartisreader.STOP"
        const val ACTION_BOOT = "app.tuyacontrol.nartisreader.BOOT"

        private const val CHANNEL_ID = "reader"
        private const val NOTIFICATION_ID = 101

        fun start(context: Context, action: String) {
            ReaderLog.init(context)
            val intent = Intent(context, ReaderService::class.java).setAction(action)
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                ReaderLog.e("Не удалось запустить службу", e)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)

    private lateinit var settings: Settings
    private lateinit var history: ReadingHistory
    private lateinit var ntfy: NtfyClient
    private lateinit var meterReader: MeterReader

    @Volatile
    private var running = true

    @Volatile
    private var commandRunning = false

    private var commandThread: Thread? = null
    private var readJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ReaderLog.init(this)
        settings = Settings(this)
        history = ReadingHistory(this)
        ntfy = NtfyClient(settings)
        meterReader = MeterReader(applicationContext, settings)
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Запуск…"))
        acquireWifiLock()
        ReaderLog.i("Служба запущена")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (!settings.isConfigured()) {
            ReaderLog.e("Не настроено: выберите счётчик и проверьте тему ntfy")
            stopSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_STOP) {
            settings.serviceEnabled = false
            AlarmReceiver.cancel(this)
            ReaderLog.i("Команда остановки службы")
            stopSelf()
            return START_NOT_STICKY
        }

        val enabled = settings.serviceEnabled
        if (enabled) {
            scheduleNext()
            if (settings.cmdTopic.isNotBlank()) startCommandThread()
        } else {
            AlarmReceiver.cancel(this)
        }

        if (action == ACTION_BOOT) {
            ReaderLog.i("Запуск после загрузки или обновления")
            scope.launch {
                delay(15_000)
                send("Счётчик: служба запущена", "Телефон загрузился; следующее чтение по расписанию.", 3)
            }
        }

        when (action) {
            ACTION_READ_NOW -> readNow(manual = true, temporary = !enabled)
            ACTION_READ -> readNow(manual = false, temporary = !enabled)
            ACTION_RELOAD -> {
                if (System.currentTimeMillis() - settings.lastReadAt > settings.intervalMin * 60_000L) {
                    readNow(manual = false, temporary = !enabled)
                } else {
                    updateNotificationIdle()
                }
            }

            else -> {
                if (System.currentTimeMillis() - settings.lastReadAt > 5 * 60_000L) {
                    readNow(manual = false, temporary = !enabled)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        commandRunning = false
        ntfy.stop()
        readJob?.cancel()
        scope.cancel()
        releaseWakeLock()
        runCatching { wifiLock?.release() }
        wifiLock = null
        commandThread?.interrupt()
        commandThread = null
        runCatching { stopForeground(true) }
        ReaderLog.i("Служба остановлена")
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ReaderLog.i("Задача закрыта, служба остаётся")
        super.onTaskRemoved(rootIntent)
    }

    // ---------- Чтение ----------

    private fun readNow(manual: Boolean, temporary: Boolean) {
        if (!busy.compareAndSet(false, true)) {
            if (manual) scope.launch { send("Счётчик занят", "Уже идёт чтение, подождите.", 3) }
            return
        }
        acquireWakeLock()
        updateNotification("Читаю счётчик…")
        readJob = scope.launch {
            var lastError: Exception? = null
            var reading: MeterReading? = null
            try {
                if (!Permissions.bluetooth(this@ReaderService)) {
                    throw SecurityException("нет разрешения Bluetooth")
                }
                for (attempt in 1..2) {
                    try {
                        ReaderLog.i("Чтение, попытка $attempt")
                        reading = meterReader.readOnce()
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        ReaderLog.e("Попытка $attempt не удалась", e)
                        if (attempt < 2) delay(20_000)
                    }
                }
                val result = reading
                if (result != null) {
                    onReading(result, manual)
                } else {
                    onReadFailed(lastError ?: IOException("неизвестная ошибка"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onReadFailed(e)
            } finally {
                busy.set(false)
                releaseWakeLock()
                if (settings.serviceEnabled) scheduleNext() else AlarmReceiver.cancel(this@ReaderService)
                updateNotificationIdle()
                ReaderLog.i("Цикл чтения завершён")
                if (temporary && !settings.serviceEnabled) stopSelf()
            }
        }
    }

    private fun onReading(reading: MeterReading, manual: Boolean) {
        val now = System.currentTimeMillis()
        val wasFailing = settings.failCount > 0
        val record = ReadingRecord(
            time = now,
            total = reading.totalKwh,
            t1 = reading.t1Kwh,
            t2 = reading.t2Kwh,
            t3 = reading.t3Kwh,
            power = reading.powerW,
            voltageA = reading.voltageA,
            voltageB = reading.voltageB,
            voltageC = reading.voltageC,
            currentA = reading.currentA,
            currentB = reading.currentB,
            currentC = reading.currentC,
            neutralCurrent = reading.neutralCurrent,
            frequency = reading.frequency,
        )
        history.append(record)
        settings.lastReadAt = now
        settings.lastError = ""
        settings.failCount = 0
        settings.failNotifiedAt = 0
        val line = MessageFormat.readingText(reading, now)
        settings.lastReadingText = line
        ReaderLog.i("Прочитано: $line")

        if (settings.sendEvery || manual) {
            val (title, message) = MessageFormat.reading(reading, now, manual)
            if (send(title, message, settings.priority)) {
                ReaderLog.i("Показание отправлено в ntfy")
            } else {
                ReaderLog.e("Показание сохранено, но не отправлено")
            }
        }

        if (wasFailing && settings.alerts) {
            send("Счётчик: связь восстановлена", "Последнее чтение: $line", 3)
        }
        if (settings.dailySummary) maybeDailySummary()
    }

    private fun onReadFailed(error: Exception) {
        val now = System.currentTimeMillis()
        val count = settings.failCount + 1
        settings.failCount = count
        settings.lastError = (error.message ?: error.javaClass.simpleName).take(300)
        ReaderLog.e("Чтение не удалось ($count)", error)
        if (settings.alerts && (count == 1 || now - settings.failNotifiedAt > 6 * 60 * 60 * 1000L)) {
            val text = buildString {
                append("Не удалось прочитать счётчик: ").append(settings.lastError)
                if (settings.lastReadingText.isNotBlank()) {
                    append("\nПоследнее чтение: ").append(settings.lastReadingText)
                }
            }
            if (send("Счётчик НАРТИС: нет связи", text, 4, listOf("warning"))) {
                settings.failNotifiedAt = now
            }
        }
    }

    private fun maybeDailySummary() {
        val today = LocalDate.now()
        val todayKey = today.toString()
        if (settings.lastDailyDate == todayKey) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (hour < 9) return
        val totals = DailySummary.forDate(history.all(), today.minusDays(1))
        if (totals == null) {
            settings.lastDailyDate = todayKey
            ReaderLog.i("Сводка за вчера: нет данных")
            return
        }
        val (title, message) = MessageFormat.daily(totals)
        if (send(title, message, 3)) {
            settings.lastDailyDate = todayKey
            ReaderLog.i("Сводка за вчера отправлена")
        } else {
            ReaderLog.e("Сводку за вчера не удалось отправить")
        }
    }

    // ---------- Отправка и команды ----------

    private fun send(title: String, message: String, priority: Int, tags: List<String> = emptyList()): Boolean {
        ensureWifi()
        return ntfy.publish(title, message, priority, tags)
    }

    private fun ensureWifi() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        if (!wm.isWifiEnabled) {
            @Suppress("DEPRECATION")
            runCatching { wm.isWifiEnabled = true }
            try {
                Thread.sleep(3_000)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun startCommandThread() {
        if (commandRunning) return
        if (settings.cmdTopic.isBlank()) return
        commandRunning = true
        val topic = settings.cmdTopic.trim()
        commandThread = Thread({
            ReaderLog.i("Слушаю команды в ntfy (тема ${NtfyClient.mask(topic)})")
            ntfy.streamCommands({ commandRunning && running }) { text -> handleCommand(text) }
            ReaderLog.i("Поток команд завершён")
        }, "nartis-commands").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun handleCommand(raw: String) {
        val text = raw.trim().lowercase(Locale.ROOT)
        ReaderLog.i("Команда из ntfy: $text")
        when {
            text == "сейчас" || text == "now" || text == "прочитать" -> {
                if (busy.get()) {
                    send("Счётчик занят", "Уже идёт чтение, подождите.", 3)
                } else {
                    send("Чтение по запросу", "Запускаю внеочередное чтение…", 3)
                    readNow(manual = true, temporary = !settings.serviceEnabled)
                }
            }

            text == "статус" || text == "status" -> publishStatus()
            text == "лог" || text == "log" -> publishLog()
            text == "помощь" || text == "help" || text == "/help" -> publishHelp()
            text.startsWith("интервал") -> {
                val minutes = text.filter { it.isDigit() }.toIntOrNull()
                if (minutes == null) {
                    send("Интервал", "Напишите, например: интервал 30", 3)
                } else {
                    settings.intervalMin = minutes
                    scheduleNext()
                    send("Интервал изменён", "Теперь раз в ${settings.intervalMin} мин.", 3)
                }
            }

            else -> send(
                "Неизвестная команда",
                "Доступно: сейчас, статус, лог, помощь, интервал N",
                3,
            )
        }
    }

    private fun publishStatus() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        val battery = batteryPercent()
        val charging = isCharging()
        val network = isNetworkAvailable()
        val text = buildString {
            append("Служба: ").append(if (settings.serviceEnabled) "включена" else "выключена")
            append("\nПоследнее чтение: ")
            append(if (settings.lastReadAt > 0) MessageFormat.dateTime(settings.lastReadAt) else "нет")
            if (settings.lastReadingText.isNotBlank()) append(" (").append(settings.lastReadingText).append(")")
            append("\nСледующее: ")
            append(if (settings.nextReadAt > 0) MessageFormat.dateTime(settings.nextReadAt) else "—")
            append("\nЗаряд: ").append(battery).append('%').append(if (charging) " (зарядка)" else "")
            append("\nСеть: ").append(if (network) "есть" else "нет")
            append("\nОшибка: ").append(settings.lastError.ifBlank { "нет" })
            append("\nВерсия: ").append(version)
            append("\nТелефон: ").append(Build.MODEL).append(", Android ").append(Build.VERSION.RELEASE)
        }
        send("Статус счётчика", text, 3)
    }

    private fun publishLog() {
        val log = ReaderLog.tail(30).take(3_500).ifBlank { "Журнал пуст" }
        send("Журнал счётчика", log, 3)
    }

    private fun publishHelp() {
        send(
            "Команды счётчика",
            "сейчас — прочитать вне очереди\n" +
                "статус — заряд, связь, последнее чтение\n" +
                "лог — последние строки журнала\n" +
                "интервал 30 — изменить период",
            3,
        )
    }

    private fun batteryPercent(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val direct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (direct in 0..100) return direct
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun isCharging(): Boolean {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    @Suppress("DEPRECATION")
    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val info = cm.activeNetworkInfo ?: return false
        return info.isConnected
    }

    // ---------- Расписание, блокировки, уведомление ----------

    private fun scheduleNext() {
        if (!settings.serviceEnabled) {
            AlarmReceiver.cancel(this)
            settings.nextReadAt = 0
            return
        }
        val next = Schedule.nextSlot(System.currentTimeMillis(), settings.intervalMin)
        AlarmReceiver.schedule(this, next)
        settings.nextReadAt = next
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nartis:reader").apply {
            setReferenceCounted(false)
            acquire()
        }
        ReaderLog.i("Wi-Fi lock удерживается")
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nartis:read").apply {
            setReferenceCounted(false)
            acquire(10 * 60_000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val flags = if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getActivity(this, 0, intent, flags)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder.setSmallIcon(R.drawable.ic_stat_meter)
            .setContentTitle("Счётчик НАРТИС")
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_LOW)
        }
        return builder.build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun updateNotificationIdle() {
        val text = buildString {
            if (settings.lastReadAt > 0) {
                append("Последнее: ").append(MessageFormat.time(settings.lastReadAt))
            }
            if (settings.nextReadAt > 0) {
                if (isNotEmpty()) append(" · ")
                append("дальше: ").append(MessageFormat.time(settings.nextReadAt))
            }
            if (settings.lastError.isNotBlank() && settings.failCount > 0) {
                append(" · ошибка")
            }
        }.ifBlank { "Ожидание" }
        updateNotification(text)
    }
}
