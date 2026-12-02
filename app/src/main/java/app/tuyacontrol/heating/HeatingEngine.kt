package app.tuyacontrol.heating

import android.content.Context
import app.tuyacontrol.cloud.DpSpec
import app.tuyacontrol.cloud.TuyaApiException
import app.tuyacontrol.cloud.TuyaCloudClient
import app.tuyacontrol.cloud.TUYA_NOT_SUBSCRIBED_CODES
import app.tuyacontrol.background.SyncTargets
import app.tuyacontrol.data.AppLog
import app.tuyacontrol.data.CredentialsStore
import app.tuyacontrol.energy.EnergyDb
import app.tuyacontrol.sensor.Reading
import app.tuyacontrol.sensor.SensorDb
import app.tuyacontrol.rubetek.RubetekClient
import app.tuyacontrol.rubetek.RubetekMapper
import app.tuyacontrol.rubetek.RubetekStore
import app.tuyacontrol.ControlMode
import app.tuyacontrol.xiaomi.XiaomiCloud
import app.tuyacontrol.xiaomi.XiaomiHub
import app.tuyacontrol.xiaomi.XiaomiMapper
import app.tuyacontrol.xiaomi.XiaomiStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.pow
import kotlin.math.roundToLong

/** Расчёт планов и запись их в облачное расписание термостатов. */
class HeatingEngine(context: Context, private val duty: Boolean = false) {

    private val app = context.applicationContext
    /** Настройки профиля: «Отопление» или «Дежурство» (duty). */
    val store = HeatingStore(app, duty)

    /** Зона для расчёта: в «Дежурстве» не копим тепло и не греем выше дежурной +1°. */
    private fun planZone(zone: HeatZone): HeatZone = if (duty) zone.dutyPlanZone() else zone
    private val weather = Weather(app)

    /** Цены по часам на сегодня из тарифов, введённых в приложении. */
    suspend fun prices(): HourPrices = withContext(Dispatchers.IO) {
        val today = LocalDate.now()
        val tariffs = runCatching { EnergyDb(app).tariffs() }.getOrDefault(emptyList())
            .filter { it.covers(today) && it.zones.isNotEmpty() }
        val t = tariffs.firstOrNull { it.deviceId == null } ?: tariffs.firstOrNull()
            ?: return@withContext HourPrices.default()
        val max = t.zones.maxOf { it.price }
        val price = DoubleArray(24)
        val zone = IntArray(24)
        for (h in 0 until 24) {
            val z = t.zoneAt(h)
            zone[h] = z ?: -1
            price[h] = if (z != null) t.zones[z].price else max
        }
        HourPrices.of(price, zone)
    }

    /** Прогноз, поправленный по уличному датчику (если он выбран и исправен). */
    suspend fun forecast(s: HeatingSettings): Weather.Forecast {
        val f = weather.forecast(s.latitude, s.longitude)
        val bias = outdoorBias(s, f) ?: return f
        AppLog.i("Отопление: поправка прогноза по уличному датчику %+.1f°".format(bias))
        return Weather.Forecast(DoubleArray(f.temps.size) { f.temps[it] + bias }, f.fresh, f.yesterday, bias)
    }

    /** Последняя свежая температура зоны (не старше 2 часов); null — нет данных. */
    fun currentTemp(zone: HeatZone): Double? {
        val id = zone.tempDeviceId ?: zone.deviceId ?: return null
        val code = runCatching {
            SyncTargets(app).sensors()
                .firstOrNull { it.id == id }?.temperature?.code
        }.getOrNull() ?: "temp_current"
        val r = runCatching { SensorDb(app).last(id, code) }.getOrNull() ?: return null
        if (System.currentTimeMillis() - r.time > 2 * 3600_000L) return null
        return r.value
    }

    /** Состояние уличного датчика: последнее значение и время, null — не выбран или нет данных. */
    fun outdoorLast(s: HeatingSettings): Reading? {
        val id = s.outdoorSensorId ?: return null
        val code = s.outdoorCode ?: return null
        return runCatching { SensorDb(app).last(id, code) }.getOrNull()
    }

    /**
     * Средняя разница «датчик − прогноз» за последние сутки по часам. Датчик считается исправным,
     * если присылал данные последние 3 часа и есть хотя бы 6 часов для сравнения.
     */
    private suspend fun outdoorBias(s: HeatingSettings, f: Weather.Forecast): Double? = withContext(Dispatchers.IO) {
        val id = s.outdoorSensorId ?: return@withContext null
        val code = s.outdoorCode ?: return@withContext null
        val db = SensorDb(app)
        val last = db.last(id, code) ?: return@withContext null
        val now = System.currentTimeMillis()
        if (now - last.time > 3 * 3600_000L) return@withContext null
        val zone = java.time.ZoneId.systemDefault()
        val todayStart = LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli()
        val from = todayStart - 24 * 3600_000L
        val points = db.series(id, code, from, now, 3600_000L)
        val diffs = points.mapNotNull { p ->
            val idx = ((p.time - from) / 3600_000L).toInt()
            val fc = when {
                idx in 0 until 24 -> f.yesterday[idx]
                idx - 24 in f.temps.indices -> f.temps[idx - 24] - 0.0
                else -> Double.NaN
            }
            // только последние 24 часа
            if (p.time < now - 24 * 3600_000L || fc.isNaN()) null else p.avg - fc
        }
        if (diffs.size < 6) return@withContext null
        diffs.average().coerceIn(-6.0, 6.0)
    }

    /**
     * Записать план каждой зоны в расписание её термостата и сразу выставить уставку текущего часа.
     * Возвращает построчный отчёт.
     */
    suspend fun deploy(client: TuyaCloudClient, s: HeatingSettings, onlyZone: String? = null): String {
        val prices = prices()
        val forecast = forecast(s)
        val lines = mutableListOf<String>()
        var ok = 0
        // Расписания телефона: оставляем только зоны с включённым управлением, обновляемые перезапишем
        val controlled = s.zones.filter { it.control }.mapNotNull { it.deviceId }.toSet()
        val schedules = store.loadSchedules().filterKeys { it in controlled && !isOnOff(it) }.toMutableMap()
        for (zone in s.zones) {
            if (!zone.control || (onlyZone != null && zone.id != onlyZone)) continue
            val id = zone.deviceId ?: continue
            // Конвекторы Rubetek: расписания уставок у них нет — переключает телефон по будильнику
            // Конвекторы Rubetek: температура — та, что выставлена на конвекторе; по плану только включаем и
            // выключаем таймерами, которые хранятся в самом модуле (работают без интернета и телефона)
            if (XiaomiMapper.isXiaomi(id)) {
                try {
                    val d = XiaomiHub(app).readOne(id, ControlMode.AUTO)
                        ?: throw IllegalStateException("обогреватель не найден в Mi Home")
                    val own = (d.status["temp_set"] as? Number)?.toDouble()?.let { it / 10.0.pow(d.spec["temp_set"]?.scale ?: 0) }
                        ?: throw IllegalStateException("неизвестна уставка обогревателя")
                    val planned = HeatingPlanner.plan(
                        rubetekZone(planZone(zone), own), prices, forecast.temps, 1.0,
                        peakBan = !planZone(zone).peakHeat, onOff = true,
                        startTemp = currentTemp(zone), startHour = LocalTime.now().hour,
                    )
                    val plan = HeatingPlanner.deployPlan(planned)
                    val nowMinute = LocalTime.now().let { it.hour * 60 + it.minute }
                    val events = onOffEvents(plan)
                    val foreign = writeMiTimers(XiaomiCloud(XiaomiStore(app)), id, zone.name, events)
                    // Текущее состояние — разовой командой; в ежедневные таймеры его не пишем
                    val desired = desiredNow(plan, nowMinute)
                    if (d.status["switch"] != desired) {
                        runCatching { XiaomiHub(app).send(id, "switch", desired, ControlMode.AUTO) }
                            .onFailure { AppLog.e("Отопление: ${zone.name} — не удалось переключить обогреватель сейчас", it) }
                    }
                    schedules.remove(id)
                    lines += "${zone.name}: расписание Mi Home — " + events.joinToString(", ") { (m, on) ->
                        "%02d:%02d %s".format(m / 60, m % 60, if (on) "вкл" else "выкл")
                    } + " (температура ${own.toInt()}° с обогревателя)" +
                        (if (foreign > 0) "; удалено чужих таймеров: $foreign" else "") +
                        fallbackNote(planned)
                    ok++
                } catch (e: Exception) {
                    AppLog.e("Отопление: ${zone.name} — Mi Home не ответил", e)
                    lines += "${zone.name}: ошибка Mi Home — ${e.message ?: e.javaClass.simpleName}"
                }
                continue
            }
            if (RubetekMapper.isRubetek(id)) {
                try {
                    val rubetek = RubetekClient(RubetekStore(app))
                    val device = rubetek.allDevices().firstOrNull { it.id == id }
                        ?: throw IllegalStateException("конвектор не найден в Rubetek")
                    val real = (device.status["temp_set"] as? Number)?.toDouble()
                    // Дежурство: считаем, что на конвекторе стоит дежурная уставка (обычно 12°), а не домашняя
                    val own = zone.assumedSetpoint ?: real
                        ?: throw IllegalStateException("неизвестна уставка конвектора")
                    val planned = HeatingPlanner.plan(
                        rubetekZone(planZone(zone), own), prices, forecast.temps, 1.0,
                        peakBan = !planZone(zone).peakHeat, onOff = true,
                        startTemp = currentTemp(zone), startHour = LocalTime.now().hour,
                    )
                    val plan = HeatingPlanner.deployPlan(planned)
                    val nowMinute = LocalTime.now().let { it.hour * 60 + it.minute }
                    val events = onOffEvents(plan)
                    writeRubetekTimers(rubetek, id, events)
                    // Текущее состояние — разовой командой; в ежедневные таймеры его не пишем
                    val desired = desiredNow(plan, nowMinute)
                    runCatching { setRubetekNow(device, rubetek, desired) }
                        .onFailure { AppLog.e("Отопление: ${zone.name} — не удалось переключить конвектор сейчас", it) }
                    schedules.remove(id)
                    lines += "${zone.name}: таймеры в модуле — " + events.joinToString(", ") { (m, on) ->
                        "%02d:%02d %s".format(m / 60, m % 60, if (on) "вкл" else "выкл")
                    } + (if (zone.assumedSetpoint != null) {
                        " (считается, что на конвекторе ${own.toInt()}°; сейчас на нём ${real?.let { "${it.toInt()}°" } ?: "неизвестно"})"
                    } else " (температура ${own.toInt()}° с конвектора)") + fallbackNote(planned)
                    ok++
                } catch (e: Exception) {
                    AppLog.e("Отопление: ${zone.name} — Rubetek не ответил", e)
                    lines += "${zone.name}: ошибка Rubetek — ${e.message ?: e.javaClass.simpleName}"
                }
                continue
            }
            try {
                val spec = specOf(client, id)
                val stepSpec = spec[setpointCode(spec) ?: "heating_temp_stop"]
                setpointCommands(spec, 20.0) ?: throw IllegalStateException("нет уставки температуры")
                val planned = HeatingPlanner.plan(
                    planZone(zone), prices, forecast.temps, stepOf(stepSpec),
                    startTemp = currentTemp(zone), startHour = LocalTime.now().hour,
                )
                val plan = HeatingPlanner.deployPlan(planned)

                // Термостат с недельной программой на борту: пишем план прямо в него (работает без интернета)
                val model = runCatching { client.getThingModel(id) }.getOrDefault(emptyMap())
                val progCode = PROGRAM_CODES.firstOrNull { model[it]?.writable == true }
                if (progCode != null) {
                    lines += writeProgram(client, zone, id, progCode, plan, prices) + fallbackNote(planned)
                    ok++
                    continue
                }

                val instructs = (0 until 24)
                    .filter { h -> h == 0 || plan.setpoints[h] != plan.setpoints[(h + 23) % 24] }
                    .map { h -> "%02d:00".format(h) to setpointCommands(spec, plan.setpoints[h])!! }
                val viaPhone = try {
                    client.replaceDailyTimers(id, TIMER_CATEGORY, instructs, "Мой дом: ${zone.name}")
                    false
                } catch (e: TuyaApiException) {
                    if (e.code in TUYA_NOT_SUBSCRIBED_CODES) throw e
                    // Устройство без стандартных команд (батарея в ванной): расписание Tuya не принимает —
                    // переключает телефон, как конвекторы Rubetek
                    AppLog.i("Отопление: ${zone.name} — облачное расписание не принято (${e.code} ${e.message}), переключает телефон")
                    schedules[id] = plan.setpoints
                    true
                }

                // Сразу — уставка текущего часа. Ничего не включаем и режим не меняем: только уставки
                val now = mutableListOf<Pair<String, Any?>>()
                now += setpointCommands(spec, plan.setpoints[LocalTime.now().hour])!!
                runCatching { sendTuya(client, id, now) }
                    .onFailure { AppLog.e("Отопление: ${zone.name} — уставка сейчас не отправлена", it) }

                lines += (if (viaPhone) {
                    "${zone.name}: план в телефоне, переключений ${changes(plan.setpoints)}"
                } else {
                    "${zone.name}: записано ${instructs.size} переключений"
                }) + fallbackNote(planned)
                ok++
            } catch (e: Exception) {
                AppLog.e("Отопление: ${zone.name} — план не записан", e)
                lines += "${zone.name}: ошибка — ${describe(e)}"
            }
        }
        if (lines.isEmpty()) lines += "Нет зон с включённым управлением"
        store.saveSchedules(schedules)
        HeatingAlarm.scheduleNext(app)
        val report = lines.joinToString("\n")
        store.deployedAt = System.currentTimeMillis()
        store.deployResult = report
        AppLog.i("Отопление: план записан ($ok зон)\n$report")
        return report
    }

    /**
     * Выключить управление зоной: перестать обновлять уставки. Текущие значения на устройстве не трогаем,
     * только убираем наше облачное расписание и будильник телефона.
     */
    /** Что поменялось при переключении управления зоной: сама зона и зоны другой вкладки с тем же прибором. */
    data class ControlChange(val zone: HeatZone, val on: Boolean, val displaced: List<HeatZone>)

    private fun title(duty: Boolean) = if (duty) "Дежурство" else "Отопление"

    /**
     * Включить или выключить управление зоной (только настройки, без облака). Прибор управляется только
     * с одной вкладки: при включении управление тем же прибором на другой вкладке выключается.
     */
    fun switchControl(zoneId: String, on: Boolean): ControlChange? {
        val s = store.load()
        val zone = s.zones.firstOrNull { it.id == zoneId } ?: return null
        store.save(s.copy(zones = s.zones.map { if (it.id == zoneId) it.copy(control = on) else it }))
        var displaced = emptyList<HeatZone>()
        if (on && zone.deviceId != null) {
            val other = HeatingStore(app, !duty)
            val o = other.load()
            displaced = o.zones.filter { it.control && it.deviceId == zone.deviceId }
            if (displaced.isNotEmpty()) {
                other.save(o.copy(zones = o.zones.map { if (it.control && it.deviceId == zone.deviceId) it.copy(control = false) else it }))
            }
        }
        return ControlChange(zone.copy(control = on), on, displaced)
    }

    /**
     * Записать переключение в приборы. Перевод с другой вкладки: сначала снимаются её таймеры и расписания,
     * потом ставятся таймеры этой вкладки. Выключение: наши таймеры снимаются.
     */
    suspend fun applyControl(client: TuyaCloudClient, ch: ControlChange): String {
        val lines = mutableListOf<String>()
        if (!ch.on) {
            lines += stopZone(client, ch.zone)
            return lines.joinToString("\n")
        }
        for (z in ch.displaced) {
            lines += "«${z.name}»: управление выключено на вкладке «${title(!duty)}»"
            lines += stopZone(client, z)
        }
        lines += deploy(client, store.loadActive(), onlyZone = ch.zone.id)
        return lines.joinToString("\n")
    }

    /** Сообщение для экрана о переводе прибора с другой вкладки (null — не переводили). */
    fun displacedNote(ch: ControlChange): String? = ch.displaced.takeIf { it.isNotEmpty() }?.let { d ->
        d.joinToString(", ") { "«${it.name}»" } + ": управление выключено на вкладке «${title(!duty)}», прибор переведён на «${title(duty)}»"
    }

    suspend fun stopZone(client: TuyaCloudClient, zone: HeatZone): String {
        val id = zone.deviceId ?: return "${zone.name}: нет устройства"
        store.saveSchedules(store.loadSchedules() - id)
        HeatingAlarm.scheduleNext(app)
        if (XiaomiMapper.isXiaomi(id)) {
            val line = try {
                val n = clearMiTimers(XiaomiCloud(XiaomiStore(app)), id, onlyOurs = true)
                store.setDeployedTimers(id, null)
                "${zone.name}: наших таймеров Mi Home снято: $n, обогреватель не трогали"
            } catch (e: Exception) {
                AppLog.e("Отопление: ${zone.name} — таймеры Mi Home не сняты", e)
                "${zone.name}: ошибка Mi Home — ${e.message ?: e.javaClass.simpleName}"
            }
            store.deployResult = line
            return line
        }
        if (RubetekMapper.isRubetek(id)) {
            // Rubetek: все таймеры модуля отключаем; сам конвектор не трогаем (вкл остаётся вкл, выкл — выкл)
            val line = try {
                writeRubetekTimers(RubetekClient(RubetekStore(app)), id, emptyList())
                "${zone.name}: таймеры модуля отключены, конвектор не трогали"
            } catch (e: Exception) {
                AppLog.e("Отопление: ${zone.name} — таймеры Rubetek не сняты", e)
                "${zone.name}: ошибка Rubetek — ${e.message ?: e.javaClass.simpleName}"
            }
            store.deployResult = line
            return line
        }
        runCatching { client.deleteTimers(id, TIMER_CATEGORY) }
            .onFailure { AppLog.e("Отопление: ${zone.name} — расписание не снято", it) }
        // Программу в термостате не трогаем: он продолжает работать по ней, приложение её больше не меняет
        store.setDeployedProgram(id, null)
        val line = "${zone.name}: управление выключено, уставки больше не меняются"
        store.deployResult = line
        AppLog.i("Отопление: $line")
        return line
    }

    /** Убрать наше расписание со всех термостатов. */
    suspend fun disable(client: TuyaCloudClient, s: HeatingSettings): String {
        val lines = mutableListOf<String>()
        store.saveSchedules(emptyMap())
        HeatingAlarm.cancel(app)
        for (zone in s.zones) {
            val id = zone.deviceId ?: continue
            if (XiaomiMapper.isXiaomi(id)) {
                lines += runCatching { clearMiTimers(XiaomiCloud(XiaomiStore(app)), id, onlyOurs = true) }
                    .fold({ "${zone.name}: таймеров Mi Home снято: $it" }, { "${zone.name}: ошибка Mi Home — ${it.message}" })
                continue
            }
            if (RubetekMapper.isRubetek(id)) {
                lines += "${zone.name}: телефон больше не переключает"
                continue
            }
            lines += try {
                // Если у устройства облачного расписания не было (переключал телефон) — ошибку не считаем
                client.deleteTimers(id, TIMER_CATEGORY)
                "${zone.name}: расписание снято"
            } catch (e: Exception) {
                "${zone.name}: ошибка — ${describe(e)}"
            }
        }
        store.deployResult = "Автопилот выключен"
        return lines.joinToString("\n")
    }

    /** Выставить уставку конвектору Rubetek (и включить его, если нужно). */
    suspend fun applyRubetek(id: String, temp: Double, turnOn: Boolean = false) {
        val (house, device) = RubetekMapper.parseId(id) ?: return
        val state = mutableMapOf<String, Any>("thermostat:setTemp" to Math.round(temp).toInt().coerceIn(5, 35))
        if (turnOn) state["thermostat:setMode"] = 1
        RubetekClient(RubetekStore(app)).setState(house, device, state)
        AppLog.i("Отопление: Rubetek ${id.takeLast(6)} уставка ${state["thermostat:setTemp"]}")
    }

    /** Будильник: выставить конвекторам Rubetek уставку текущего часа и завести следующий. */
    suspend fun applyRubetekNow() {
        if (store.loadActive().zones.none { it.control }) return
        val hour = LocalTime.now().hour
        val tuya = CredentialsStore(app).load()?.let { TuyaCloudClient(it) }
        for ((id, sp) in store.loadSchedules()) {
            runCatching {
                if (RubetekMapper.isRubetek(id)) {
                    applyRubetek(id, sp[hour])
                } else if (tuya != null) {
                    val cmds = setpointCommands(specOf(tuya, id), sp[hour]) ?: return@runCatching
                    sendTuya(tuya, id, cmds)
                    AppLog.i("Отопление: ${id.takeLast(6)} уставка ${sp[hour]}")
                }
            }.onFailure { AppLog.e("Отопление: уставка по будильнику не отправлена", it) }
        }
        HeatingAlarm.scheduleNext(app)
    }

    /**
     * Команды «поставить уставку T». Батарея в ванной (терморегулятор S1TW) уставки нет — у неё порог
     * включения и выключения нагрева: выключаем на T, включаем на T − 0,5 (гистерезис как у остальных).
     */
    private fun setpointCommands(spec: Map<String, DpSpec>, t: Double): List<Pair<String, Any?>>? {
        val stop = spec["heating_temp_stop"]
        val start = spec["heating_temp_start"]
        if (setpointCode(spec) == null && stop != null && start != null) {
            return listOf("heating_temp_stop" to encode(t, stop), "heating_temp_start" to encode(t - 0.5, start))
        }
        val code = setpointCode(spec) ?: return null
        return listOf(code to encode(t, spec.getValue(code)))
    }

    /** Стандартные команды, а если устройство их не понимает — свойства Things Data Model. */
    /** Программы термостатов зон прямо сейчас: id -> состояние DP (для карточек). */
    suspend fun readPrograms(client: TuyaCloudClient, ids: List<String>): Map<String, Map<String, Any?>> =
        ids.associateWith { deviceState(client, it) }.filterValues { st -> PROGRAM_CODES.any { it in st } }

    /** Текущее состояние DP устройства (список + теневые свойства — там бывают недельные программы). */
    private suspend fun deviceState(client: TuyaCloudClient, id: String): Map<String, Any?> =
        runCatching { client.getStatus(id) }.getOrDefault(emptyMap()) +
            runCatching { client.getShadowProperties(id) }.getOrDefault(emptyMap())

    /**
     * Записать план в недельную программу термостата: 6 периодов рабочего дня (выходные записи сохраняем),
     * все дни недели — по рабочему, режим «по программе». Затем перечитать и проверить.
     */
    private suspend fun writeProgram(
        client: TuyaCloudClient,
        zone: HeatZone,
        id: String,
        code: String,
        plan: ZonePlan,
        prices: HourPrices,
    ): String {
        val periods = WeekProgram.compress(plan.setpoints, prices.price)
        val before = deviceState(client, id)
        val old = (before[code] as? String)?.let { WeekProgram.decode(code, it) }.orEmpty()
        val weekend = old.drop(WeekProgram.PERIODS).ifEmpty { listOf(WeekProgram.Period(8 * 60, 22.0), WeekProgram.Period(23 * 60, 16.0)) }
        val value = WeekProgram.encode(code, periods + weekend)!!
        // Только расписание: дни недели (все 7 по рабочему) — да, а режим и вкл/выкл не трогаем.
        // Если термостат выключен или на ручной уставке — на карточке зоны будет предупреждение
        val modes = programModes(code).filter { it.first != "mode" }
        val text = periods.joinToString(", ") { it.text() }
        fun progOf(st: Map<String, Any?>) = (st[code] as? String)?.let { WeekProgram.decode(code, it) }
        val wanted = periods + weekend
        val same = progOf(before) == wanted && modes.all { (k, v) -> before[k]?.toString() == v }
        if (same) {
            store.setDeployedProgram(id, value)
            AppLog.i("Отопление: ${zone.name} — программа в термостате уже такая: $text")
            return "${zone.name}: программа в термостате без изменений — $text"
        }
        AppLog.i("Отопление: ${zone.name} — пишу программу $code=$value ($text), дни $modes; было ${before[code]}")
        // Каждый DP отдельно и через модель устройства (week_program — нестандартные DP, обычные команды
        // их могут молча не принять); если модель не приняла — обычной командой. Ответы — в журнал
        for ((k, v) in listOf(code to value) + modes) {
            val r = runCatching { client.sendProperties(id, listOf(k to v)); "модель: принято" }
                .recoverCatching { e1 -> client.sendCommands(id, listOf(k to v)); "модель: ${describe(e1)}; команда: принято" }
                .getOrElse { "не принято: ${describe(it)}" }
            AppLog.i("Отопление: ${zone.name} — $k=$v → $r")
        }
        // Наши облачные расписания уставок этому термостату больше не нужны — они сбили бы программу
        runCatching { client.deleteTimers(id, TIMER_CATEGORY) }
        var after: Map<String, Any?> = emptyMap()
        for (attempt in 1..8) {
            kotlinx.coroutines.delay(4000)
            after = deviceState(client, id)
            if (progOf(after) == wanted && modes.all { (k, v) -> after[k]?.toString() == v }) {
                store.setDeployedProgram(id, value)
                AppLog.i("Отопление: ${zone.name} — термостат подтвердил программу (попытка $attempt)")
                return "${zone.name}: программа записана в термостат — $text"
            }
        }
        AppLog.i("Отопление: ${zone.name} — термостат НЕ подтвердил: $code=${after[code]}, дни ${modes.map { it.first + "=" + after[it.first] }}")
        throw IllegalStateException("термостат не подтвердил программу")
    }

    /**
     * Перевести термостат с недельной программой в режим «по программе» (все 7 дней по рабочему) или в ручной.
     * Каждый DP отдельно, затем проверка по состоянию прибора.
     */
    suspend fun setProgramMode(client: TuyaCloudClient, id: String, name: String, code: String, program: Boolean): String {
        val cmds = if (program) programModes(code) else listOf("mode" to manualMode(code))
        for ((k, v) in cmds) {
            val r = runCatching { client.sendProperties(id, listOf(k to v)); "модель: принято" }
                .recoverCatching { e1 -> client.sendCommands(id, listOf(k to v)); "модель: ${describe(e1)}; команда: принято" }
                .getOrElse { "не принято: ${describe(it)}" }
            AppLog.i("Отопление: $name — $k=$v → $r")
        }
        var after: Map<String, Any?> = emptyMap()
        for (attempt in 1..6) {
            kotlinx.coroutines.delay(3000)
            after = deviceState(client, id)
            if (cmds.all { (k, v) -> after[k]?.toString() == v }) {
                return "$name: режим ${if (program) "«Программа»" else "«Ручной»"} включён"
            }
        }
        AppLog.i("Отопление: $name — режим не подтверждён: ${cmds.map { it.first + "=" + after[it.first] }}")
        return "$name: ошибка — термостат не подтвердил смену режима"
    }

    private suspend fun sendTuya(client: TuyaCloudClient, id: String, cmds: List<Pair<String, Any?>>) {
        try {
            client.sendCommands(id, cmds)
        } catch (e: TuyaApiException) {
            client.sendProperties(id, cmds)
        }
    }

    /**
     * Записать в модуль Rubetek таймеры вкл/выкл: tmr:on[0..9], tmr:off[0..9].
     * Значение = (дни недели битами << 16) | минуты от полуночи; 127 — каждый день; -1 — пусто.
     * Пустой список — все 20 ячеек очищаются.
     */
    /**
     * Подобрать параметры всех зон по истории. Где подобрано и включено «подбирать» — параметры зоны
     * обновляются (за раз не больше чем вдвое, чтобы один странный день не ломал план).
     */
    suspend fun learnAll(client: TuyaCloudClient?): String {
        // Оба профиля: «Отопление» и «Дежурство» (у дежурных зон свои параметры, подбираются так же)
        val home = learnProfile(client, HeatingStore(app, false))
        val duty = HeatingStore(app, true)
        if (duty.load().zones.none { it.deviceId != null }) return home
        return home + "\nДежурство:\n" + learnProfile(client, duty)
    }

    private suspend fun learnProfile(client: TuyaCloudClient?, store: HeatingStore): String {
        val s = store.load()
        val learner = ZoneLearner(app)
        val relays = store.relayDevices
        val results = store.learned().toMutableMap()
        var zones = s.zones
        val lines = mutableListOf<String>()
        for (z in s.zones) {
            if (z.deviceId == null) continue
            var info = runCatching { learner.learn(z, s, client, z.deviceId in relays) }
                .getOrElse { LearnInfo(System.currentTimeMillis(), null, null, 0, 0, 0, it.message ?: it.javaClass.simpleName) }
            if (z.autoTune && info.problem == null && info.heatRate != null && info.lossRate != null) {
                // Измеренный подбор применяем сразу; приблизительный (Rubetek/Xiaomi) меняем осторожнее
                val updated = if (info.approximate) {
                    z.copy(
                        heatRate = info.heatRate!!.coerceIn(z.heatRate * 0.7, z.heatRate * 1.3),
                        lossRate = info.lossRate!!.coerceIn(z.lossRate * 0.7, z.lossRate * 1.3),
                    )
                } else {
                    z.copy(heatRate = info.heatRate!!, lossRate = info.lossRate!!)
                }
                zones = zones.map { if (it.id == z.id) updated else it }
                info = info.copy(applied = true)
            }
            results[z.id] = info
            lines += "${z.name}: " + (info.problem ?: "нагрев %.1f°/ч, остывание %.1f%%/ч".format(info.heatRate, (info.lossRate ?: 0.0) * 100)) +
                (if (info.approximate) " (приблизительно)" else "")
        }
        if (zones != s.zones) store.save(s.copy(zones = zones))
        store.saveLearned(results)
        return lines.joinToString("\n").ifEmpty { "Нет зон" }
    }

    /** Префикс названий таймеров Mi Home, созданных приложением. */
    private val MI_NAME = "Мой дом"

    /**
     * Снять таймеры обогревателя в Mi Home: только наши (по названию) или все. Возвращает, сколько удалено;
     * исключение — если после удаления что-то осталось.
     */
    suspend fun clearMiTimers(cloud: XiaomiCloud, id: String, onlyOurs: Boolean): Int {
        val did = XiaomiMapper.did(id)
        val before = cloud.timers(did).filter { !onlyOurs || it.name.startsWith(MI_NAME) }
        before.forEach { cloud.deleteTimer(did, it.usId) }
        if (before.isNotEmpty()) {
            val left = cloud.timers(did).filter { t -> before.any { it.usId == t.usId } }
            if (left.isNotEmpty()) throw IllegalStateException("облако Mi Home не удалило ${left.size} из ${before.size} таймеров")
        }
        return before.size
    }

    /** Снять все таймеры Mi Home обогревателя (кнопка «Очистить все»). */
    suspend fun clearMiTimers(id: String) = clearMiTimers(XiaomiCloud(XiaomiStore(app)), id, onlyOurs = false)

    /**
     * Записать план в облачное расписание Mi Home: все старые таймеры обогревателя удаляются (зона под управлением —
     * единственный источник расписания), затем создаётся по таймеру на каждое переключение и всё перечитывается.
     * Возвращает, сколько чужих таймеров удалено.
     */
    private suspend fun writeMiTimers(cloud: XiaomiCloud, id: String, zoneName: String, events: List<Pair<Int, Boolean>>): Int {
        val did = XiaomiMapper.did(id)
        val old = cloud.timers(did)
        val foreign = old.count { !it.name.startsWith(MI_NAME) }
        clearMiTimers(cloud, id, onlyOurs = false)
        for ((m, on) in events.take(MI_MAX_TIMERS)) {
            cloud.createTimer(did, "$MI_NAME: %02d:%02d %s".format(m / 60, m % 60, if (on) "вкл" else "выкл"), m, on)
        }
        var got: Set<Pair<Int, Boolean>> = emptySet()
        val want = events.take(MI_MAX_TIMERS).toSet()
        for (attempt in 1..3) {
            kotlinx.coroutines.delay(1500)
            got = cloud.timers(did).flatMap { it.asModuleTimers() }.map { it.minutes to it.on }.toSet()
            if (got == want) {
                AppLog.i("Отопление: Mi Home ${did.takeLast(4)} — облако подтвердило таймеры (попытка $attempt)")
                store.setDeployedTimers(id, events.take(MI_MAX_TIMERS))
                return foreign
            }
        }
        AppLog.i("Отопление: Mi Home ${did.takeLast(4)} — таймеры не совпали: нужно $want, в облаке $got")
        throw IllegalStateException("облако приняло, но таймеры не совпали с планом (нужно ${want.size}, в облаке ${got.size})")
    }

    /** Снять все таймеры модуля конвектора Rubetek (с проверкой; исключение — если модуль не подтвердил). */
    suspend fun clearRubetekTimers(id: String) = writeRubetekTimers(RubetekClient(RubetekStore(app)), id, emptyList())

    private suspend fun writeRubetekTimers(rubetek: RubetekClient, id: String, events: List<Pair<Int, Boolean>>) {
        val (house, device) = RubetekMapper.parseId(id) ?: return
        val ons = events.filter { it.second }.map { it.first }.take(10)
        val offs = events.filter { !it.second }.map { it.first }.take(10)
        val state = mutableMapOf<String, Any>()
        for (i in 0 until 10) {
            state["tmr:on[$i]"] = ons.getOrNull(i)?.let { (EVERY_DAY shl 16) or it } ?: -1
            state["tmr:off[$i]"] = offs.getOrNull(i)?.let { (EVERY_DAY shl 16) or it } ?: -1
        }
        rubetek.setState(house, device, state)
        AppLog.i("Отопление: Rubetek ${id.takeLast(6)} таймеры вкл=${ons.map { it / 60 }} выкл=${offs.map { it / 60 }}")

        // Проверка: облако ответило «принято», но дошло ли до модуля? Перечитываем состояние
        var got: Map<String, Any?> = emptyMap()
        // Пустой слот модуль может показывать как −1 или вовсе без поля
        fun same(k: String, v: Any): Boolean {
            val g = (got[k] as? Number)?.toLong()
            return g == (v as Number).toLong() || (g == null && v.toLong() == -1L)
        }
        for (attempt in 1..4) {
            kotlinx.coroutines.delay(3000)
            val all = rubetek.devices(house)
            if (attempt == 1) {
                // Для сравнения — таймеры всех конвекторов дома (в т.ч. заведённые в приложении Rubetek)
                all.forEach { d ->
                    val st = d.optJSONObject("state") ?: return@forEach
                    val t = st.keys().asSequence().filter { "tmr" in it || "sched" in it || "timer" in it }
                        .associateWith { st.opt(it) }
                    if (t.isNotEmpty()) AppLog.i("Rubetek таймеры «${d.optString("name")}» ${d.optString("id").takeLast(6)}: $t")
                }
            }
            val st = all.firstOrNull { it.optString("id") == device }?.optJSONObject("state") ?: continue
            got = state.keys.associateWith { k -> st.opt(k) }
            if (state.all { (k, v) -> same(k, v) }) {
                AppLog.i("Отопление: Rubetek ${id.takeLast(6)} — модуль подтвердил таймеры (попытка $attempt)")
                store.setDeployedTimers(id, if (events.isEmpty()) null else events.take(20))
                return
            }
        }
        val miss = state.filter { (k, v) -> !same(k, v) }
            .map { (k, v) -> "$k: нужно $v, в модуле ${got[k]}" }
        AppLog.i("Отопление: Rubetek ${id.takeLast(6)} — модуль НЕ подтвердил таймеры: $miss")
        throw IllegalStateException("облако приняло, но модуль таймеры не показал (${miss.size} из ${state.size})")
    }

    private fun changes(sp: DoubleArray) = (0 until 24).count { sp[it] != sp[(it + 23) % 24] }

    /** Пометка к отчёту, если вместо оптимального плана записан аварийный график. */
    private fun fallbackNote(planned: ZonePlan): String =
        if (HeatingPlanner.isUnsafe(planned)) {
            " (план не держит комфорт ${"%.1f".format(planned.shortSteps / 4.0)} ч/сутки — " +
                "в устройство записан аварийный график «греть в окнах»)"
        } else ""

    /** Разово включить/выключить конвектор Rubetek (в таймеры это не пишем). */
    private suspend fun setRubetekNow(device: app.tuyacontrol.DeviceUi, rubetek: RubetekClient, on: Boolean) {
        val (house, id) = RubetekMapper.parseId(device.id) ?: return
        val code = when {
            "switch" in device.status -> "switch"
            else -> device.status.keys.firstOrNull { it.matches(Regex("switch_\\d")) } ?: return
        }
        if (device.status[code] == on) return
        val state = RubetekMapper.toState(code, on) ?: return
        rubetek.setState(house, id, state)
    }

    private suspend fun specOf(client: TuyaCloudClient, id: String): Map<String, DpSpec> {
        val spec = runCatching { client.getSpecification(id) }.getOrDefault(emptyMap())
        return if (setpointCode(spec) != null) spec else spec + runCatching { client.getThingModel(id) }.getOrDefault(emptyMap())
    }

    /** Таймеры только на часы, где уставка меняется. */
    private fun setpointCode(spec: Map<String, DpSpec>): String? =
        if ("temp_set" in spec) "temp_set" else spec.entries.firstOrNull { (c, s) ->
            s.writable && s.type == "Integer" && "temp" in c && "set" in c
        }?.key

    private fun timerInstructs(setpoints: DoubleArray, temp: DpSpec, code: String): List<Pair<String, List<Pair<String, Any?>>>> {
        val out = mutableListOf<Pair<String, List<Pair<String, Any?>>>>()
        for (h in 0 until 24) {
            val prev = setpoints[(h + 23) % 24]
            if (h == 0 || setpoints[h] != prev) {
                out += "%02d:00".format(h) to listOf(code to encode(setpoints[h], temp))
            }
        }
        return out
    }

    companion object {
        /** Не больше таймеров на одно устройство в Mi Home (лимит облака неизвестен, берём с запасом). */
        private const val MI_MAX_TIMERS = 10

        /** Приборы, которыми план управляет таймерами вкл/выкл: Rubetek (в модуле) и Xiaomi (в облаке Mi Home). */
        fun isOnOff(id: String) = RubetekMapper.isRubetek(id) || XiaomiMapper.isXiaomi(id)

        /** Дни недели для таймеров Rubetek: все семь. */
        private const val EVERY_DAY = 127

        /**
         * Зона с конвектором Rubetek: греть выше уставки самого конвектора он не будет — ограничиваем ею
         * максимум и комфорт, иначе план рассчитывает на недостижимый «запас тепла».
         */
        fun rubetekZone(zone: HeatZone, deviceSetpoint: Double): HeatZone {
            // Конвектор держит комнату в полосе [S + h, S] (h < 0): гарантировать он может только низ полосы
            val floor = deviceSetpoint + minOf(zone.hyst, 0.0)
            // Потолок — тоже низ полосы: момент, когда таймер выключит конвектор, может прийтись на любую точку
            // полосы, «догреть до верха перед выключением» по таймеру нельзя — копить тепло конвектору нечем
            return zone.copy(
                maxTemp = minOf(zone.maxTemp, floor),
                baseTemp = minOf(zone.baseTemp, floor),
                windows = zone.windows.map { it.copy(temp = minOf(it.temp, floor)) },
            )
        }

        /** Гистерезис по умолчанию для устройства (как описал хозяин дома; если прибор сообщает — с прибора). */
        fun defaultHysteresis(d: app.tuyacontrol.DeviceUi): Double = when {
            RubetekMapper.isRubetek(d.id) -> -1.0
            XiaomiMapper.isXiaomi(d.id) -> -1.0   // как у конвектора: греет до уставки, включается на градус ниже (подстройте в зоне)
            (d.status["Temp_dif"] as? Number) != null -> (d.status["Temp_dif"] as Number).toDouble()   // спальня
            (d.status["qidongwencha"] as? Number) != null -> (d.status["qidongwencha"] as Number).toDouble() / 10  // «Temp»
            d.switchIsRelay -> -0.5                          // батарея в ванной: включение на 0,5 ниже порога
            "智能温控器" in d.productName -> 1.0               // спальня
            else -> 0.5                                       // гостиная, коридор, летняя кухня
        }

        /** Час включения/выключения по плану: в часы, где план греет, конвектор включён. (минуты, вкл?) */
        fun onOffEvents(plan: ZonePlan): List<Pair<Int, Boolean>> = HeatingPlanner.onOffEvents(plan)

        /** Нужно ли греть прямо сейчас — разовая команда, а не ежедневный таймер. */
        fun desiredNow(plan: ZonePlan, nowMinute: Int): Boolean = HeatingPlanner.desiredOnNow(plan, nowMinute)

        /** DP недельной программы термостата (в порядке предпочтения). */
        val PROGRAM_CODES = listOf("week_program3", "week_program1")

        /** Режим «работать по программе, все дни одинаково» для формата программы. */
        fun programModes(code: String): List<Pair<String, String>> = when (code) {
            // «Temp» (гостиная, коридор, кухня): mode hot — по программе (cold — вручную); work_days 3 — без выходных
            "week_program3" -> listOf("mode" to "hot", "work_days" to "3")
            // Спальня: mode auto — по программе; program_mode 70 — 7 дней по рабочему
            else -> listOf("mode" to "auto", "program_mode" to "70")
        }

        /** Значение mode «по программе»: «Temp» — hot, спальня — auto. */
        fun programModeValue(code: String): String = if (code == "week_program3") "hot" else "auto"

        /** Ручной режим термостата с программой: «Temp» — cold, спальня — manual. */
        fun manualMode(code: String): String = if (code == "week_program3") "cold" else "manual"

        /** Своя категория таймеров: расписания, заведённые вручную в Tuya Smart, не трогаем. */
        const val TIMER_CATEGORY = "moydomheat"

        /** Шаг уставки в градусах: step · 10^−scale (например, 5 при scale 1 — это 0,5°). */
        fun stepOf(spec: DpSpec?): Double {
            if (spec == null) return 0.5
            val s = spec.step.coerceAtLeast(1) / 10.0.pow(spec.scale)
            // Термостат может принимать десятые, но для плана хватает полуградуса
            return if (s in 0.05..5.0) maxOf(s, 0.5) else 0.5
        }

        /** Градусы -> значение DP с учётом множителя и допустимого диапазона. */
        fun encode(t: Double, spec: DpSpec): Long {
            var v = (t * 10.0.pow(spec.scale)).roundToLong()
            spec.min?.let { v = maxOf(v, it) }
            spec.max?.let { v = minOf(v, it) }
            return v
        }

        fun describe(e: Throwable): String = when (e) {
            is TuyaApiException -> when (e.code) {
                1106, 28841101 -> "API расписаний не подключено в облачном проекте Tuya (${e.code}). " +
                    "Добавьте сервис «Device Timing Management» (или IoT Core) в Cloud → Project → Service API"
                else -> "Tuya ${e.code}: ${e.message}"
            }
            is java.net.UnknownHostException -> "нет интернета"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
