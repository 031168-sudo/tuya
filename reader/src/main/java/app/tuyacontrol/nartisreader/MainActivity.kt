package app.tuyacontrol.nartisreader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import app.tuyacontrol.nartis.NartisBle
import app.tuyacontrol.nartis.NartisDevice
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {

    private lateinit var settings: Settings
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())

    private var scanBle: NartisBle? = null
    private var scanJob: Job? = null

    private lateinit var statusView: TextView
    private lateinit var serviceButton: Button
    private lateinit var readNowButton: Button
    private lateinit var serialInput: EditText
    private lateinit var pinInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var intervalInput: EditText
    private lateinit var deviceView: TextView
    private lateinit var scanButton: Button
    private lateinit var baseUrlInput: EditText
    private lateinit var dataTopicInput: EditText
    private lateinit var cmdTopicInput: EditText
    private lateinit var generateTopicsButton: Button
    private lateinit var copyDataTopicButton: Button
    private lateinit var copyDataLinkButton: Button
    private lateinit var copyCmdTopicButton: Button
    private lateinit var testSendButton: Button
    private lateinit var sendEveryCheck: CheckBox
    private lateinit var dailySummaryCheck: CheckBox
    private lateinit var alertsCheck: CheckBox
    private lateinit var saveButton: Button
    private lateinit var batteryButton: Button
    private lateinit var logView: TextView
    private lateinit var copyLogButton: Button
    private lateinit var clearLogButton: Button

    private val refresh = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReaderLog.init(this)
        settings = Settings(this)
        settings.ensureTopics()
        setContentView(R.layout.activity_main)
        bindViews()
        loadSettings()
        setupListeners()
        requestPermissionsIfNeeded()
        if (settings.serviceEnabled && settings.isConfigured()) {
            ReaderService.start(this, ReaderService.ACTION_RELOAD)
        }
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        scanJob?.cancel()
        runCatching { scanBle?.close() }
        scanBle = null
        scope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        statusView = findViewById<TextView>(R.id.statusView)
        serviceButton = findViewById<Button>(R.id.serviceButton)
        readNowButton = findViewById<Button>(R.id.readNowButton)
        serialInput = findViewById<EditText>(R.id.serialInput)
        pinInput = findViewById<EditText>(R.id.pinInput)
        passwordInput = findViewById<EditText>(R.id.passwordInput)
        intervalInput = findViewById<EditText>(R.id.intervalInput)
        deviceView = findViewById<TextView>(R.id.deviceView)
        scanButton = findViewById<Button>(R.id.scanButton)
        baseUrlInput = findViewById<EditText>(R.id.baseUrlInput)
        dataTopicInput = findViewById<EditText>(R.id.dataTopicInput)
        cmdTopicInput = findViewById<EditText>(R.id.cmdTopicInput)
        generateTopicsButton = findViewById<Button>(R.id.generateTopicsButton)
        copyDataTopicButton = findViewById<Button>(R.id.copyDataTopicButton)
        copyDataLinkButton = findViewById<Button>(R.id.copyDataLinkButton)
        copyCmdTopicButton = findViewById<Button>(R.id.copyCmdTopicButton)
        testSendButton = findViewById<Button>(R.id.testSendButton)
        sendEveryCheck = findViewById<CheckBox>(R.id.sendEveryCheck)
        dailySummaryCheck = findViewById<CheckBox>(R.id.dailySummaryCheck)
        alertsCheck = findViewById<CheckBox>(R.id.alertsCheck)
        saveButton = findViewById<Button>(R.id.saveButton)
        batteryButton = findViewById<Button>(R.id.batteryButton)
        logView = findViewById<TextView>(R.id.logView)
        copyLogButton = findViewById<Button>(R.id.copyLogButton)
        clearLogButton = findViewById<Button>(R.id.clearLogButton)
    }

    private fun loadSettings() {
        serialInput.setText(settings.serial)
        pinInput.setText(settings.pin)
        passwordInput.setText(settings.password)
        intervalInput.setText(settings.intervalMin.toString())
        baseUrlInput.setText(settings.baseUrl)
        dataTopicInput.setText(settings.dataTopic)
        cmdTopicInput.setText(settings.cmdTopic)
        sendEveryCheck.isChecked = settings.sendEvery
        dailySummaryCheck.isChecked = settings.dailySummary
        alertsCheck.isChecked = settings.alerts
        updateDeviceView()
    }

    private fun setupListeners() {
        serviceButton.setOnClickListener { toggleService() }
        readNowButton.setOnClickListener { readNow() }
        scanButton.setOnClickListener { startScan() }
        generateTopicsButton.setOnClickListener { confirmGenerateTopics() }
        copyDataTopicButton.setOnClickListener { copy(settings.dataTopic, "Тема показаний") }
        copyDataLinkButton.setOnClickListener { copy(dataLink(), "Ссылка") }
        copyCmdTopicButton.setOnClickListener { copy(settings.cmdTopic, "Тема команд") }
        testSendButton.setOnClickListener { testSend() }
        saveButton.setOnClickListener { if (saveSettings(true)) toast("Сохранено") }
        batteryButton.setOnClickListener { openBatterySettings() }
        copyLogButton.setOnClickListener { copy(ReaderLog.tail(200), "Журнал") }
        clearLogButton.setOnClickListener {
            ReaderLog.clear()
            refreshUi()
            toast("Журнал очищен")
        }
    }

    private fun refreshUi() {
        val text = StringBuilder()
        text.append(if (settings.serviceEnabled) "Служба включена" else "Служба выключена")
        if (settings.lastReadAt > 0) {
            text.append("\nПоследнее чтение: ").append(MessageFormat.dateTime(settings.lastReadAt))
            if (settings.lastReadingText.isNotBlank()) text.append("\n").append(settings.lastReadingText)
        } else {
            text.append("\nПоказаний ещё нет")
        }
        if (settings.serviceEnabled && settings.nextReadAt > 0) {
            text.append("\nСледующее: ").append(MessageFormat.dateTime(settings.nextReadAt))
        }
        if (settings.lastError.isNotBlank() && settings.failCount > 0) {
            text.append("\nОшибка: ").append(settings.lastError)
        }
        statusView.text = text.toString()
        serviceButton.text = if (settings.serviceEnabled) "Остановить службу" else "Запустить службу"
        updateDeviceView()
        logView.text = ReaderLog.tail(80)
    }

    private fun updateDeviceView() {
        deviceView.text = when {
            settings.deviceAddress.isNotBlank() ->
                "${settings.deviceName.ifBlank { "Счётчик" }} (${settings.deviceAddress})"

            settings.serial.isNotBlank() -> "Серийный номер ${settings.serial}"
            else -> "Счётчик не выбран"
        }
    }

    // ---------- Сохранение и служба ----------

    private fun saveSettings(showError: Boolean): Boolean {
        val dataTopic = dataTopicInput.text.toString().trim()
        val cmdTopic = cmdTopicInput.text.toString().trim()
        if (!Settings.validTopic(dataTopic)) {
            if (showError) toast("Тема показаний: только латиница, цифры, - и _")
            return false
        }
        if (cmdTopic.isNotBlank() && !Settings.validTopic(cmdTopic)) {
            if (showError) toast("Тема команд: только латиница, цифры, - и _")
            return false
        }
        val interval = intervalInput.text.toString().toIntOrNull()?.coerceIn(5, 240) ?: 30
        settings.serial = serialInput.text.toString().trim().filter { it.isDigit() }.take(12)
        settings.pin = pinInput.text.toString().trim().filter { it.isDigit() }.take(6).ifBlank { "123456" }
        settings.password = passwordInput.text.toString().trim().ifBlank { "00000001" }
        settings.intervalMin = interval
        settings.baseUrl = baseUrlInput.text.toString().trim().ifBlank { Settings.DEFAULT_BASE_URL }
        settings.dataTopic = dataTopic
        settings.cmdTopic = cmdTopic
        settings.sendEvery = sendEveryCheck.isChecked
        settings.dailySummary = dailySummaryCheck.isChecked
        settings.alerts = alertsCheck.isChecked
        intervalInput.setText(settings.intervalMin.toString())
        updateDeviceView()
        if (settings.serviceEnabled) ReaderService.start(this, ReaderService.ACTION_RELOAD)
        return true
    }

    private fun toggleService() {
        if (settings.serviceEnabled) {
            settings.serviceEnabled = false
            AlarmReceiver.cancel(this)
            stopService(Intent(this, ReaderService::class.java))
            toast("Служба остановлена")
            refreshUi()
            return
        }
        if (!saveSettings(true)) return
        if (!settings.isConfigured()) {
            toast("Сначала выберите счётчик и проверьте тему ntfy")
            return
        }
        settings.serviceEnabled = true
        ReaderService.start(this, ReaderService.ACTION_RELOAD)
        toast("Служба запущена")
        refreshUi()
    }

    private fun readNow() {
        if (!saveSettings(true)) return
        if (!settings.isConfigured()) {
            toast("Выберите счётчик и проверьте тему ntfy")
            return
        }
        ReaderService.start(this, ReaderService.ACTION_READ_NOW)
        toast("Чтение запущено: результат будет в журнале и в ntfy")
    }

    private fun testSend() {
        if (!saveSettings(true)) return
        if (settings.dataTopic.isBlank()) {
            toast("Не задана тема показаний")
            return
        }
        toast("Отправляю…")
        scope.launch {
            val ok = NtfyClient(settings).publish(
                "Проверка связи",
                "Тестовое сообщение от читалки счётчика.",
                3,
            )
            withContext(Dispatchers.Main) {
                toast(if (ok) "Отправлено" else "Не отправлено, смотрите журнал")
            }
        }
    }

    // ---------- Поиск и сопряжение ----------

    private fun startScan() {
        if (settings.serviceEnabled) {
            toast("Сначала остановите службу")
            return
        }
        if (!Permissions.bluetooth(this)) {
            requestPermissionsIfNeeded()
            toast("Разрешите Bluetooth и геолокацию")
            return
        }
        if (!saveSettings(true)) return
        scanBle?.close()
        scanJob?.cancel()
        val ble = NartisBle(applicationContext) { ReaderLog.i("Поиск: $it") }
        scanBle = ble
        val found = linkedMapOf<String, NartisDevice>()
        val error = AtomicReference<String?>(null)
        toast("Ищу 10 секунд…")
        scanJob = scope.launch {
            try {
                ble.startScan(
                    onFound = { device -> synchronized(found) { found[device.address] = device } },
                    onError = { message ->
                        error.set(message)
                        ReaderLog.e("Поиск: $message")
                    },
                )
                delay(10_000)
            } catch (e: Exception) {
                error.set(e.message ?: e.javaClass.simpleName)
                ReaderLog.e("Поиск не удался", e)
            } finally {
                ble.stopScan()
                val devices = synchronized(found) { found.values.sortedByDescending { it.rssi } }
                withContext(Dispatchers.Main) {
                    if (devices.isEmpty()) {
                        toast(error.get() ?: "Счётчик не найден. Включите Bluetooth и подойдите ближе.")
                    } else {
                        showDeviceDialog(devices)
                    }
                }
            }
        }
    }

    private fun showDeviceDialog(devices: List<NartisDevice>) {
        val labels = devices.map { "${it.name}  (${it.address}, ${it.rssi} дБм)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Выберите счётчик")
            .setItems(labels) { _, which -> onDeviceSelected(devices[which]) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun onDeviceSelected(device: NartisDevice) {
        settings.deviceAddress = device.address
        settings.deviceName = device.name
        val digits = digitsFrom(device.name)
        if (digits.isNotBlank()) {
            settings.serial = digits
            serialInput.setText(digits)
        }
        updateDeviceView()
        AlertDialog.Builder(this)
            .setTitle("Счётчик выбран")
            .setMessage("Сопрячь сейчас? Телефон покажет запрос PIN — введите ${settings.pin}.")
            .setPositiveButton("Сопрячь") { _, _ -> bondDevice(device) }
            .setNegativeButton("Позже", null)
            .show()
    }

    private fun bondDevice(device: NartisDevice) {
        toast("Смотрите запрос сопряжения; PIN ${settings.pin}")
        scope.launch {
            val ble = NartisBle(applicationContext) { ReaderLog.i("Сопряжение: $it") }
            try {
                ble.connect(device.address, settings.pin, bondIfNeeded = true)
                withContext(Dispatchers.Main) { toast("Сопряжение и связь: успешно") }
            } catch (e: Exception) {
                ReaderLog.e("Сопряжение не удалось", e)
                withContext(Dispatchers.Main) {
                    toast("Не удалось: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                runCatching { ble.close() }
            }
        }
    }

    private fun digitsFrom(name: String): String =
        Regex("\\d{6,}").findAll(name).map { it.value }.maxByOrNull { it.length } ?: ""

    // ---------- Разное ----------

    private fun confirmGenerateTopics() {
        AlertDialog.Builder(this)
            .setTitle("Новые темы?")
            .setMessage("Старые темы перестанут работать. Подписку в ntfy на телефоне в Москве нужно будет обновить.")
            .setPositiveButton("Сгенерировать") { _, _ ->
                settings.regenerateTopics()
                dataTopicInput.setText(settings.dataTopic)
                cmdTopicInput.setText(settings.cmdTopic)
                if (settings.serviceEnabled) {
                    stopService(Intent(this, ReaderService::class.java))
                    handler.postDelayed({ ReaderService.start(this, ReaderService.ACTION_RELOAD) }, 500)
                }
                toast("Темы обновлены")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun dataLink(): String {
        val base = settings.normalizedBaseUrl()
        val public = if (base == "http://ntfy.sh") "https://ntfy.sh" else base
        return "$public/${settings.dataTopic}"
    }

    private fun copy(text: String, label: String) {
        if (text.isBlank()) {
            toast("Пусто")
            return
        }
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Скопировано: $label")
    }

    private fun openBatterySettings() {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                startActivity(
                    Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName")),
                )
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:$packageName")),
            )
        } catch (_: Exception) {
            toast("Откройте настройки приложения вручную")
        }
    }

    private fun requestPermissionsIfNeeded() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                wanted += Manifest.permission.BLUETOOTH_SCAN
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                wanted += Manifest.permission.BLUETOOTH_CONNECT
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                wanted += Manifest.permission.ACCESS_FINE_LOCATION
            }
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), REQUEST_PERMISSIONS)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 100
    }
}
