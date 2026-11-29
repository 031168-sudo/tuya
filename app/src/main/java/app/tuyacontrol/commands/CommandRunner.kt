package app.tuyacontrol.commands

import android.content.Context
import app.tuyacontrol.ControlMode
import app.tuyacontrol.DeviceUi
import app.tuyacontrol.xiaomi.XiaomiHub
import app.tuyacontrol.cloud.TuyaCloudClient
import app.tuyacontrol.data.AppLog
import app.tuyacontrol.data.Category
import app.tuyacontrol.data.CredentialsStore
import app.tuyacontrol.data.DevicePref
import app.tuyacontrol.heating.HeatingEngine
import app.tuyacontrol.rubetek.RubetekClient
import app.tuyacontrol.rubetek.RubetekMapper
import app.tuyacontrol.rubetek.RubetekStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.math.pow
import kotlin.math.roundToLong

enum class StepStatus { WAIT, RUNNING, OK, FAIL }

/** Строка окна выполнения: одно действие на одно устройство (или зону). */
data class Step(val title: String, val status: StepStatus = StepStatus.WAIT, val detail: String? = null)

/**
 * Выполнение команды: действия по очереди, каждое — на каждое устройство группы, и каждое ОБЯЗАТЕЛЬНО
 * подтверждается чтением состояния обратно. Нет подтверждения — красный крест.
 */
class CommandRunner(context: Context) {

    private val app = context.applicationContext
    private val engine = HeatingEngine(app)
    private val dutyEngine = HeatingEngine(app, true)
    private val tuya: TuyaCloudClient? by lazy { CredentialsStore(app).load()?.let { TuyaCloudClient(it) } }
    private val rubetek: RubetekClient by lazy { RubetekClient(RubetekStore(app)) }
    private val xiaomi by lazy { XiaomiHub(app) }

    /** Единица работы: заголовок строки и само выполнение (null — подтверждено, текст — почему нет). */
    private class Job(val title: String, val run: suspend () -> String?)

    suspend fun run(
        command: Command,
        devices: List<DeviceUi>,
        categories: List<Category>,
        prefs: Map<String, DevicePref>,
        onUpdate: (List<Step>) -> Unit,
    ) {
        val jobs = command.actions.flatMap { expand(it, devices, categories, prefs) }
        val steps = jobs.map { Step(it.title) }.toMutableList()
        onUpdate(steps.toList())
        AppLog.i("Команда «${command.name}»: шагов ${jobs.size}")
        jobs.forEachIndexed { i, job ->
            steps[i] = steps[i].copy(status = StepStatus.RUNNING)
            onUpdate(steps.toList())
            val error = try {
                withTimeout(90_000) { job.run() }
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            steps[i] = steps[i].copy(status = if (error == null) StepStatus.OK else StepStatus.FAIL, detail = error)
            AppLog.i("Команда «${command.name}»: ${job.title} — ${error ?: "подтверждено"}")
            onUpdate(steps.toList())
        }
    }

    // ---------- Разворачивание действий по устройствам ----------

    private fun expand(a: Action, devices: List<DeviceUi>, categories: List<Category>, prefs: Map<String, DevicePref>): List<Job> {
        if (a.kind.target == Target.ZONES) return zoneJobs(engine, a.kind == ActionKind.ZONES_CONTROL_ON)
        if (a.kind.target == Target.DUTY_ZONES) return zoneJobs(dutyEngine, a.kind == ActionKind.DUTY_ZONES_ON)
        if (a.kind.target == Target.ZONE || a.kind.target == Target.DUTY_ZONE) {
            val on = a.kind == ActionKind.ZONE_CONTROL_ON || a.kind == ActionKind.DUTY_ZONE_ON
            val e = if (a.kind.target == Target.DUTY_ZONE) dutyEngine else engine
            val one = zoneJobs(e, on, a.deviceId)
            return one.ifEmpty { listOf(Job("${a.deviceName}: ${a.kind.title}") { "зона не найдена" }) }
        }
        val label = "${a.kind.title}${a.temp?.let { " ${fmt(it)}°" } ?: ""}"
        // Конкретное устройство
        if (a.deviceId != null) {
            val d = devices.firstOrNull { it.id == a.deviceId }
                ?: return listOf(Job("${a.deviceName ?: a.deviceId}: $label") { "устройство не найдено в списке — обновите устройства" })
            return listOf(Job("${d.name}: $label") { perform(a, d) })
        }
        // Старые команды: вся группа
        val group = groupDevices(a.kind.target, devices, categories, prefs)
        if (group.isEmpty()) return listOf(Job("${a.text()} — нет устройств") { "в группе «${a.kind.target.title}» нет устройств" })
        return group.map { d -> Job("${d.name}: $label") { perform(a, d) } }
    }

    /** Управление зонами вкладки «Отопление» или «Дежурство» — так же, как переключатель на экране. */
    private fun zoneJobs(e: HeatingEngine, on: Boolean, onlyId: String? = null): List<Job> {
        val tab = if (e === dutyEngine) "Дежурство" else "Отопление"
        val zones = e.store.load().zones.filter { it.deviceId != null && (onlyId == null || it.id == onlyId) }
        if (zones.isEmpty()) return if (onlyId != null) emptyList() else listOf(Job("$tab: зон нет") { "нет зон на вкладке «$tab»" })
        return zones.map { z ->
            Job("$tab, зона «${z.name}»: управление ${if (on) "вкл" else "выкл"}") {
                val c = tuya ?: return@Job "нет ключей Tuya"
                val ch = e.switchControl(z.id, on) ?: return@Job "зона не найдена"
                val report = e.applyControl(c, ch)
                if ("ошибка" in report.lowercase()) report else null
            }
        }
    }

    // ---------- Выполнение на устройстве ----------

    private suspend fun perform(a: Action, d: DeviceUi): String? { return when (a.kind) {
        ActionKind.RUBETEK_ON, ActionKind.RUBETEK_OFF -> rubetekSet(d, "switch", a.kind == ActionKind.RUBETEK_ON)
        ActionKind.RUBETEK_SET_TEMP -> rubetekSet(d, "temp_set", (a.temp ?: return "не задана температура").roundToLong())
        ActionKind.HEATING_MODE_ON -> tuyaHeatingMode(d, true, null)
        ActionKind.HEATING_MODE_OFF -> tuyaHeatingMode(d, false, null)
        ActionKind.HEATING_MODE_SET_TEMP -> tuyaHeatingMode(d, true, a.temp ?: return "не задана температура")
        ActionKind.XIAOMI_ON, ActionKind.XIAOMI_OFF -> xiaomiSet(d, "switch", a.kind == ActionKind.XIAOMI_ON)
        ActionKind.XIAOMI_SET_TEMP -> {
            val code = d.setpointCode ?: return "у устройства нет уставки"
            // Уставка в пределах прибора (у обогревателя Mi S — 18…28°)
            xiaomiSet(d, code, encodeTemp(d, code, a.temp ?: return "не задана температура"))
        }
        ActionKind.RUBETEK_CLEAR_TIMERS -> {
            engine.clearRubetekTimers(d.id)
            null
        }

        ActionKind.HEATING_ON, ActionKind.HEATING_OFF -> {
            if (d.heatingModeOn != null) {
                return tuyaHeatingMode(d, a.kind == ActionKind.HEATING_ON, null)
            }
            val code = DeviceUi.MAIN_SWITCHES.firstOrNull { it in d.status } ?: return "у устройства нет выключателя"
            tuyaSet(d, listOf(code to (a.kind == ActionKind.HEATING_ON)))
        }

        ActionKind.WATER_ON, ActionKind.WATER_OFF -> {
            val code = DeviceUi.MAIN_SWITCHES.firstOrNull { it in d.status } ?: return "у устройства нет выключателя"
            tuyaSet(d, listOf(code to (a.kind == ActionKind.WATER_ON)))
        }

        ActionKind.HEATING_MANUAL, ActionKind.HEATING_AUTO -> {
            if (d.heatingModeOn != null) return "у этого термостата нет режима ручной/программа — только heating/keep off"
            val (manual, auto) = modes(d) ?: return "у термостата нет режима"
            tuyaSet(d, listOf("mode" to if (a.kind == ActionKind.HEATING_MANUAL) manual else auto))
        }

        ActionKind.HEATING_SET_TEMP -> {
            if (d.heatingModeOn != null) {
                return tuyaHeatingMode(d, true, a.temp ?: return "не задана температура")
            }
            val (manual, _) = modes(d) ?: return "у термостата нет режима"
            val code = d.setpointCode ?: return "у термостата нет уставки"
            val raw = encodeTemp(d, code, a.temp ?: return "не задана температура")
            tuyaSet(d, listOf("mode" to manual, code to raw))
        }

        ActionKind.BATH_ON, ActionKind.BATH_OFF -> {
            val on = a.kind == ActionKind.BATH_ON
            val (start, stop) = if (on) DeviceUi.PRESET_ON else DeviceUi.PRESET_OFF
            val s = encodeTemp(d, "heating_temp_start", start)
            val t = encodeTemp(d, "heating_temp_stop", stop)
            // Порог включения всегда ниже порога выключения
            tuyaSet(d, if (on) listOf("heating_temp_stop" to t, "heating_temp_start" to s) else listOf("heating_temp_start" to s, "heating_temp_stop" to t))
        }

        ActionKind.WATER_TIMERS_ON, ActionKind.WATER_TIMERS_OFF -> waterTimers(d, a.kind == ActionKind.WATER_TIMERS_ON)
        ActionKind.ZONES_CONTROL_ON, ActionKind.ZONES_CONTROL_OFF, ActionKind.ZONE_CONTROL_ON, ActionKind.ZONE_CONTROL_OFF,
        ActionKind.DUTY_ZONES_ON, ActionKind.DUTY_ZONES_OFF, ActionKind.DUTY_ZONE_ON, ActionKind.DUTY_ZONE_OFF -> "не для устройства"
    } }

    /** Ручной и «по программе» режимы термостата: спальня — manual/auto, «Temp» — cold/hot. */
    private fun modes(d: DeviceUi): Pair<String, String>? = d.programModes

    private fun encodeTemp(d: DeviceUi, code: String, t: Double): Long {
        val spec = d.spec[code]
        val scale = spec?.scale ?: 0
        val step = (spec?.step ?: 1).coerceAtLeast(1)
        var v = (t * 10.0.pow(scale)).roundToLong()
        v = (v / step) * step
        spec?.min?.let { v = maxOf(v, it) }
        spec?.max?.let { v = minOf(v, it) }
        return v
    }

    private fun fmt(t: Double) = if (t % 1.0 == 0.0) t.toInt().toString() else t.toString().replace('.', ',')

    /**
     * TC02W: heating/keep off — режимные DP, а не реле switch_1. Если задана температура,
     * добавляем уставку set_temp в том же пакете.
     */
    private suspend fun tuyaHeatingMode(d: DeviceUi, on: Boolean, temp: Double?): String? {
        val wanted = mutableListOf<Pair<String, Any>>()
        if (on) {
            wanted += "heating" to true
            wanted += "manual_off" to false
        } else {
            wanted += "manual_off" to true
            wanted += "heating" to false
        }
        wanted += "cooling" to false
        wanted += "timer" to false
        val cmds = wanted.filter { (code, _) -> d.spec[code]?.writable != false }.ifEmpty { wanted }.toMutableList()
        if (temp != null) {
            val code = d.setpointCode ?: return "у устройства нет уставки"
            cmds += code to encodeTemp(d, code, temp)
        }
        return tuyaSet(d, cmds)
    }

    /** Отправить DP по одному (порядок важен) и дождаться, что устройство сообщит именно эти значения. */
    private suspend fun tuyaSet(d: DeviceUi, cmds: List<Pair<String, Any>>): String? {
        val c = tuya ?: return "нет ключей Tuya"
        for ((i, cmd) in cmds.withIndex()) {
            if (i > 0) delay(2000)
            if (d.thingModel) {
                c.sendProperties(d.id, listOf(cmd))
            } else {
                try {
                    c.sendCommands(d.id, listOf(cmd))
                } catch (e: Exception) {
                    c.sendProperties(d.id, listOf(cmd))
                }
            }
        }
        var last: Map<String, Any?> = emptyMap()
        repeat(6) {
            delay(2500)
            last = runCatching { c.getStatus(d.id) }.getOrDefault(emptyMap()) +
                runCatching { c.getShadowProperties(d.id) }.getOrDefault(emptyMap())
            if (cmds.all { (k, v) -> same(last[k], v) }) return null
        }
        return "устройство не подтвердило: " + cmds.filter { (k, v) -> !same(last[k], v) }.joinToString { (k, v) -> "$k=${last[k]} вместо $v" }
    }

    private fun same(actual: Any?, wanted: Any): Boolean = when (wanted) {
        is Boolean -> actual == wanted || actual?.toString() == wanted.toString()
        is Number -> (actual as? Number)?.toDouble() == wanted.toDouble() || actual?.toString()?.toDoubleOrNull() == wanted.toDouble()
        else -> actual?.toString() == wanted.toString()
    }

    /** Rubetek: команда в облако модуля и ожидание, что модуль сообщит новое значение. */
    private suspend fun rubetekSet(d: DeviceUi, code: String, value: Any): String? {
        val (house, device) = RubetekMapper.parseId(d.id) ?: return "неизвестное устройство"
        val state = RubetekMapper.toState(code, value) ?: return "команда не поддерживается"
        rubetek.setState(house, device, state)
        var got: Any? = null
        repeat(8) {
            delay(3000)
            val now = rubetek.devices(house).firstOrNull { it.optString("id") == device }
                ?.let { RubetekMapper.toDevice(house, "", false, it) }
            got = now?.status?.get(code)
            if (got != null && same(got, value)) return null
        }
        return "модуль показывает $code=$got"
    }

    /** Xiaomi: команда (Wi-Fi, иначе облако) и проверка, что прибор сообщает новое значение. */
    private suspend fun xiaomiSet(d: DeviceUi, code: String, value: Any): String? {
        val mode = ControlMode.AUTO
        xiaomi.send(d.id, code, value, mode)
        var got: Any? = null
        repeat(5) {
            delay(1500)
            got = xiaomi.readOne(d.id, mode)?.takeIf { it.online }?.status?.get(code)
            if (got != null && same(got, value)) return null
        }
        return "устройство показывает $code=$got"
    }

    /** Все облачные таймеры розетки включить/выключить и проверить. */
    private suspend fun waterTimers(d: DeviceUi, on: Boolean): String? {
        val c = tuya ?: return "нет ключей Tuya"
        val timers = c.listTimers(d.id)
        if (timers.isEmpty()) return null
        timers.filter { it.enabled != on }.map { it.category to it.groupId }.distinct()
            .forEach { (cat, gid) -> c.setTimerEnabled(d.id, cat, gid, on) }
        delay(1000)
        val fresh = c.listTimers(d.id)
        val wrong = fresh.count { it.enabled != on }
        return if (wrong == 0) null else "не переключено $wrong из ${fresh.size} событий"
    }
}
