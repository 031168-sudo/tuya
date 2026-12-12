package app.tuyacontrol

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tuyacontrol.data.NtfyStore
import app.tuyacontrol.nartis.MeterReading
import app.tuyacontrol.nartis.NartisBle
import app.tuyacontrol.nartis.NartisDevice
import app.tuyacontrol.nartis.NartisMeter
import app.tuyacontrol.nartis.NartisSnapshot
import app.tuyacontrol.nartis.NartisStore
import app.tuyacontrol.nartis.NtfyNartis
import app.tuyacontrol.nartis.NusBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class NartisUiState(
    val devices: List<NartisDevice> = emptyList(),
    val scanning: Boolean = false,
    val busy: Boolean = false,
    val status: String = "",
    val log: List<String> = emptyList(),
    val reading: MeterReading? = null,
    /** Серийный номер своего счётчика; подключаемся только к прибору с этим номером. */
    val serial: String = "",
    val pin: String = "123456",
    val password: String = "00000001",
    val lastReadAt: Long = 0,
    val history: List<NartisSnapshot> = emptyList(),
    /** Тема ntfy, в которую читалка на даче публикует показания. */
    val ntfyTopic: String = "",
    val ntfyBusy: Boolean = false,
    val ntfyStatus: String = "",
)

/** Чтение счётчика НАРТИС по Bluetooth: поиск, подключение, показания. */
class NartisViewModel(application: Application) : AndroidViewModel(application) {

    private val store = NartisStore(application)
    private val ntfyStore = NtfyStore(application)
    private val initialHistory = store.snapshots()

    private val _state = MutableStateFlow(
        NartisUiState(
            serial = store.serial,
            pin = store.pin,
            password = store.password,
            ntfyTopic = ntfyStore.dataTopic,
            // После перезапуска показываем последние сохранённые показания (без токов/напряжений)
            reading = readingFromSnapshot(initialHistory.lastOrNull()),
            lastReadAt = initialHistory.lastOrNull()?.time ?: 0L,
            history = initialHistory,
        ),
    )
    val state: StateFlow<NartisUiState> = _state.asStateFlow()

    private var ble: NartisBle? = null

    fun setPin(value: String) {
        val pin = value.filter { c -> c.isDigit() }.take(6)
        store.pin = pin
        _state.update { it.copy(pin = pin) }
    }

    fun setPassword(value: String) {
        store.password = value
        _state.update { it.copy(password = value) }
    }

    fun setSerial(value: String) {
        val serial = value.filter { it.isDigit() }.take(12)
        store.serial = serial
        _state.update { it.copy(serial = serial) }
    }

    fun setNtfyTopic(value: String) {
        // Принимаем и голое имя темы, и адрес вида https://ntfy.sh/<тема>
        val topic = value.trim().trim('/').substringAfterLast('/')
        ntfyStore.dataTopic = topic
        _state.update { it.copy(ntfyTopic = topic, ntfyStatus = "") }
    }

    /**
     * Забирает показания из ntfy, куда их отправляет читалка на даче.
     * В историю попадают общий расход и Т1–Т3; повторы по времени заменяются.
     */
    fun syncFromNtfy() {
        val topic = _state.value.ntfyTopic.trim()
        if (topic.isBlank()) {
            _state.update { it.copy(ntfyStatus = "Укажите тему ntfy из читалки на даче") }
            return
        }
        if (_state.value.ntfyBusy) return
        _state.update { it.copy(ntfyBusy = true, ntfyStatus = "Запрашиваю ntfy…") }
        viewModelScope.launch {
            try {
                val snapshots = withContext(Dispatchers.IO) { NtfyNartis.fetch(topic) }
                val history = withContext(Dispatchers.IO) { store.merge(snapshots) }
                val last = snapshots.lastOrNull()
                _state.update { s ->
                    // Данные из ntfy показываем, только если они свежее прочитанных по Bluetooth
                    val fresher = last != null && last.time > s.lastReadAt
                    s.copy(
                        ntfyBusy = false,
                        history = history,
                        ntfyStatus = if (last == null) {
                            "В ntfy нет показаний за 12 часов"
                        } else {
                            "Из ntfy: ${snapshots.size} показаний, последнее " +
                                SimpleDateFormat("dd.MM, HH:mm", Locale("ru")).format(Date(last.time))
                        },
                        lastReadAt = maxOf(s.lastReadAt, last?.time ?: 0L),
                        reading = if (fresher) readingFromSnapshot(last) else s.reading,
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        ntfyBusy = false,
                        ntfyStatus = "ntfy: ${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun clearLog() = _state.update { it.copy(log = emptyList()) }

    fun startScan() {
        val existing = ble ?: NartisBle(getApplication(), ::log).also { ble = it }
        _state.update { it.copy(scanning = true, devices = emptyList(), status = "Ищу счётчик…") }
        try {
            existing.startScan(
                onFound = { d ->
                    _state.update { s ->
                        val others = s.devices.filterNot { it.address == d.address }
                        s.copy(devices = (others + d).sortedByDescending { it.rssi })
                    }
                },
                onError = { msg ->
                    _state.update { it.copy(scanning = false, status = msg) }
                },
            )
        } catch (e: SecurityException) {
            _state.update { it.copy(scanning = false, status = "Нет разрешения на Bluetooth") }
        }
    }

    fun stopScan() {
        ble?.stopScan()
        _state.update { it.copy(scanning = false) }
    }

    private var autoJob: Job? = null

    /** Пока приложение открыто — проверять раз в 30 минут, не устарели ли показания. */
    fun startAutoRead() {
        if (autoJob?.isActive == true) return
        autoJob = viewModelScope.launch {
            autoReadIfNeeded()
            while (isActive) {
                delay(30 * 60_000L)
                reloadHistory()
                autoReadIfNeeded()
            }
        }
    }

    fun stopAutoRead() {
        autoJob?.cancel()
        autoJob = null
    }

    /** Читать, если последние данные старше 30 минут. */
    fun autoReadIfNeeded() {
        val s = _state.value
        if (s.serial.isBlank() || s.busy) return
        if (!hasBluetoothPermission()) return
        if (System.currentTimeMillis() - s.lastReadAt < 30 * 60_000L) return
        read()
    }

    /** Подхватить показания, которые мог прочитать ночной фоновый работник. */
    fun reloadHistory() {
        val history = store.snapshots()
        _state.update {
            it.copy(
                history = history,
                lastReadAt = maxOf(it.lastReadAt, history.lastOrNull()?.time ?: 0L),
            )
        }
    }

    /** Ищет только свой счётчик по серийному номеру и читает его. */
    fun read() {
        if (_state.value.busy) return
        val serial = _state.value.serial.trim()
        if (serial.isBlank()) {
            _state.update { it.copy(status = "Укажите серийный номер счётчика") }
            return
        }
        val s = _state.value
        val link = ble ?: NartisBle(getApplication(), ::log).also { ble = it }
        _state.update {
            // Старые показания не стираем: если чтение не удастся, останутся последние
            it.copy(busy = true, status = "Ищу счётчик $serial…", log = emptyList())
        }
        viewModelScope.launch {
            var bridge: NusBridge? = null
            try {
                val device = findMeter(link, serial)
                    ?: throw IllegalStateException("счётчик с номером $serial не найден рядом")
                withContext(Dispatchers.IO) {
                    link.connect(device.address, s.pin)
                    // Счётчику нужно немного времени после включения уведомлений
                    kotlinx.coroutines.delay(500)
                    bridge = NusBridge(link, ::log).also { it.start() }
                    val reading = NartisMeter.read(bridge!!.port, s.password, ::log)
                    val now = System.currentTimeMillis()
                    val snap = NartisSnapshot(
                        time = now,
                        total = reading.totalKwh,
                        t1 = reading.t1Kwh,
                        t2 = reading.t2Kwh,
                        t3 = reading.t3Kwh,
                    )
                    val history = store.add(snap)
                    _state.update {
                        it.copy(
                            reading = reading,
                            status = "Готово",
                            lastReadAt = now,
                            history = history,
                        )
                    }
                }
            } catch (e: Exception) {
                log("Ошибка: ${e.message ?: e.javaClass.simpleName}")
                _state.update { it.copy(status = "Не удалось: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                withContext(Dispatchers.IO) {
                    runCatching { bridge?.close() }
                    runCatching { link.close() }
                }
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun hasBluetoothPermission(): Boolean {
        val context = getApplication<Application>()
        val permission = if (Build.VERSION.SDK_INT >= 31) {
            Manifest.permission.BLUETOOTH_SCAN
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private suspend fun findMeter(link: NartisBle, serial: String): NartisDevice? {
        val found = CompletableDeferred<NartisDevice>()
        link.startScan(
            onFound = { d ->
                if (d.name.contains(serial, ignoreCase = true)) {
                    found.complete(d)
                    link.stopScan()
                }
            },
            onError = { msg ->
                _state.update { it.copy(status = msg) }
            },
        )
        val result = withTimeoutOrNull(15_000) { found.await() }
        link.stopScan()
        return result
    }

    private fun readingFromSnapshot(s: NartisSnapshot?): MeterReading? = s?.let {
        MeterReading(
            totalKwh = it.total,
            t1Kwh = it.t1,
            t2Kwh = it.t2,
            t3Kwh = it.t3,
            powerW = null,
            voltageA = null,
            voltageB = null,
            voltageC = null,
            currentA = null,
            currentB = null,
            currentC = null,
            neutralCurrent = null,
            frequency = null,
            serial = null,
            withPassword = true,
        )
    }

    private fun log(line: String) {
        _state.update { s ->
            s.copy(log = (s.log + line).takeLast(1000))
        }
    }

    override fun onCleared() {
        runCatching { ble?.close() }
        super.onCleared()
    }
}
