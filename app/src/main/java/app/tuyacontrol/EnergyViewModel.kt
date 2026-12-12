package app.tuyacontrol

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tuyacontrol.cloud.TuyaCloudClient
import app.tuyacontrol.data.AppLog
import app.tuyacontrol.data.CredentialsStore
import app.tuyacontrol.energy.CustomPeriod
import app.tuyacontrol.energy.DayEnergy
import app.tuyacontrol.energy.EnergyDb
import app.tuyacontrol.energy.EnergyDevice
import app.tuyacontrol.energy.EnergyMeta
import app.tuyacontrol.energy.EnergyReport
import app.tuyacontrol.energy.EnergyReports
import app.tuyacontrol.energy.EnergySync
import app.tuyacontrol.energy.EnergyWindow
import app.tuyacontrol.energy.PeriodType
import app.tuyacontrol.energy.Tariff
import app.tuyacontrol.nartis.NartisCompare
import app.tuyacontrol.nartis.NartisCompareBuilder
import app.tuyacontrol.nartis.NartisSnapshot
import app.tuyacontrol.nartis.NartisStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

data class EnergyUiState(
    val devices: List<EnergyDevice> = emptyList(),
    /** null — все устройства вместе. */
    val selected: String? = null,
    val period: PeriodType = PeriodType.MONTH,
    val anchor: LocalDate = LocalDate.now(),
    /** «Свой период»: с какого по какой день; null — обычный период. */
    val custom: CustomPeriod? = null,
    /** Часы дня [с, по): 0..24 — весь день. Действуют на экране «День». */
    val hourFrom: Int = 0,
    val hourTo: Int = 24,
    val report: EnergyReport? = null,
    val meta: Map<String, EnergyMeta> = emptyMap(),
    val tariffs: List<Tariff> = emptyList(),
    /** Сверка с НАРТИС; null — счётчик ещё не настроен или выбран один счётчик. */
    val nartisCompare: NartisCompare? = null,
    val syncing: Boolean = false,
    val progress: String? = null,
    val message: String? = null,
)

private class Loaded(
    val days: List<DayEnergy>,
    val hourly: Map<Pair<String, LocalDate>, DoubleArray>,
    val profiles: Map<String, DoubleArray>,
    val tariffs: List<Tariff>,
    val meta: Map<String, EnergyMeta>,
    val nartis: List<NartisSnapshot>,
)

class EnergyViewModel(application: Application) : AndroidViewModel(application) {

    private val db = EnergyDb(application)
    private val sync = EnergySync(db)
    private val credentials = CredentialsStore(application)
    private val nartisStore = NartisStore(application)

    private val _state = MutableStateFlow(EnergyUiState())
    val state: StateFlow<EnergyUiState> = _state.asStateFlow()

    /** Список устройств со счётчиком приходит с главного экрана. */
    fun setDevices(devices: List<EnergyDevice>) {
        val sorted = devices.sortedBy { it.name.lowercase() }
        if (sorted == _state.value.devices) return
        _state.update { s ->
            s.copy(devices = sorted, selected = s.selected?.takeIf { id -> sorted.any { it.id == id } })
        }
        reload()
        // Автоматически докачиваем историю, если давно не обновляли
        viewModelScope.launch {
            val stale = withContext(Dispatchers.IO) {
                sorted.any { d ->
                    val m = db.meta(d.id)
                    m == null || System.currentTimeMillis() - m.updatedAt > 3_600_000L
                }
            }
            if (stale) syncAll()
        }
    }

    fun select(deviceId: String?) {
        _state.update { it.copy(selected = deviceId) }
        reload()
    }

    fun setPeriod(type: PeriodType, anchor: LocalDate = _state.value.anchor) {
        _state.update { it.copy(period = type, anchor = anchor, custom = null) }
        reload()
    }

    /** Пункт «Свой период»: при первом выборе показываем последние 7 дней. */
    fun openCustom() {
        _state.update { s ->
            if (s.custom != null) s else {
                val to = LocalDate.now()
                s.copy(custom = CustomPeriod(to.minusDays(6), to))
            }
        }
        reload()
    }

    /** «Свой период»: с [from] по [to] включительно. */
    fun setCustomRange(from: LocalDate, to: LocalDate) {
        _state.update { it.copy(custom = CustomPeriod(from, to)) }
        reload()
    }

    /** Выбрать часы дня: с [from]:00 до [to]:00 (to — конец последнего часа, 1..24). */
    fun setHours(from: Int, to: Int) {
        val f = from.coerceIn(0, 23)
        val t = to.coerceIn(f + 1, 24)
        _state.update { it.copy(hourFrom = f, hourTo = t) }
        reload()
    }

    fun shift(delta: Long) {
        _state.update { s ->
            val c = s.custom
            if (c == null) {
                s.copy(anchor = EnergyReports.shift(s.period, s.anchor, delta))
            } else {
                // Сдвигаем весь свой период на его же длину
                val d = delta * c.days
                s.copy(custom = CustomPeriod(c.start.plusDays(d), c.end.plusDays(d)))
            }
        }
        reload()
    }

    fun today() {
        val now = LocalDate.now()
        _state.update { s ->
            val c = s.custom
            if (c == null) s.copy(anchor = now) else s.copy(custom = CustomPeriod(now.minusDays(c.days - 1), now))
        }
        reload()
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    /** Тарифы нужны и вне экрана «Энергия» — например, на карточке счётчика НАРТИС. */
    fun refreshTariffs() {
        viewModelScope.launch {
            val tariffs = withContext(Dispatchers.IO) { db.tariffs() }
            _state.update { it.copy(tariffs = tariffs) }
        }
    }

    // ---------- Тарифы ----------

    fun saveTariff(t: Tariff) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { db.saveTariff(t) }
            reload()
        }
    }

    fun deleteTariff(id: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { db.deleteTariff(id) }
            reload()
        }
    }

    // ---------- Загрузка истории ----------

    fun syncAll() {
        if (_state.value.syncing) return
        val creds = credentials.load() ?: return
        val devices = _state.value.devices
        if (devices.isEmpty()) return
        val client = TuyaCloudClient(creds)
        viewModelScope.launch {
            _state.update { it.copy(syncing = true, progress = "Загрузка истории…") }
            val errors = mutableListOf<String>()
            for ((index, d) in devices.withIndex()) {
                // Пауза между счётчиками, чтобы не упираться в лимит частоты запросов журнала Tuya
                if (index > 0) delay(3_000)
                try {
                    sync.sync(client, d) { p -> _state.update { it.copy(progress = p) } }
                } catch (e: Exception) {
                    errors += "${d.name}: ${e.message ?: e.javaClass.simpleName}"
                }
                reload()
            }
            _state.update {
                it.copy(
                    syncing = false,
                    progress = null,
                    message = if (errors.isEmpty()) "История обновлена" else errors.joinToString("\n"),
                )
            }
            AppLog.i("Синхронизация энергии завершена, ошибок: ${errors.size}")
        }
    }

    private var reloadJob: Job? = null

    fun reload() {
        // Более ранняя загрузка могла закончиться позже и показать устаревшие данные
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            val s = _state.value
            val ids = s.selected?.let { listOf(it) } ?: s.devices.map { it.id }
            val (from, to) = s.custom?.let { it.start to it.end } ?: EnergyReports.range(s.period, s.anchor)
            // Сверка может захватить день до начала периода — читаем с запасом.
            val loadFrom = from.minusDays(2)
            val loadTo = to.plusDays(1)
            val loaded = withContext(Dispatchers.IO) {
                Loaded(
                    days = db.getDays(ids, loadFrom, loadTo),
                    hourly = db.getHours(ids, loadFrom, loadTo),
                    profiles = db.hourlyProfile(ids),
                    tariffs = db.tariffs(),
                    meta = s.devices.mapNotNull { d -> db.meta(d.id)?.let { d.id to it } }.toMap(),
                    nartis = nartisStore.snapshots(),
                )
            }
            val tariffs = loaded.tariffs
            val meta = loaded.meta
            val names = s.devices.associate { it.id to it.name }
            val report = withContext(Dispatchers.Default) {
                EnergyReports.build(
                    s.period, s.anchor, loaded.days, loaded.hourly, loaded.profiles, tariffs, names, LocalDate.now(),
                    s.hourFrom, s.hourTo, s.custom,
                )
            }
            // Сверка с НАРТИС имеет смысл только для всех счётчиков вместе
            val compare = if (s.selected == null && s.devices.isNotEmpty()) {
                withContext(Dispatchers.Default) {
                    NartisCompareBuilder.build(
                        history = loaded.nartis,
                        fromMillis = EnergyWindow.dayStart(from),
                        toMillis = EnergyWindow.dayStart(to.plusDays(1)),
                        days = loaded.days,
                        hourly = loaded.hourly,
                        profiles = loaded.profiles,
                        tariffs = tariffs,
                        deviceIds = s.devices.map { it.id },
                        deviceNames = names,
                    )
                }
            } else {
                null
            }
            _state.update {
                // Пока грузили, пользователь мог сменить период — применяем только актуальный отчёт
                if (it.period == s.period && it.anchor == s.anchor && it.selected == s.selected &&
                    it.hourFrom == s.hourFrom && it.hourTo == s.hourTo && it.custom == s.custom
                ) {
                    it.copy(report = report, tariffs = tariffs, meta = meta, nartisCompare = compare)
                } else {
                    it.copy(tariffs = tariffs, meta = meta)
                }
            }
        }
    }
}
