package app.tuyacontrol.nartis

import app.tuyacontrol.energy.DayEnergy
import app.tuyacontrol.energy.EnergyReports
import app.tuyacontrol.energy.EnergyWindow
import app.tuyacontrol.energy.Tariff
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max

/** Сверка одного регистра Т1/Т2/Т3 с соответствующей зоной тарифа. */
data class CompareRegister(
    val index: Int,
    val officialKwh: Double?,
    val mineKwh: Double,
)

/**
 * Итог сверки показаний НАРТИС с моими счётчиками за [fromTime, toTime).
 * available = false — данных недостаточно; reason объясняет почему.
 */
data class NartisCompare(
    val available: Boolean,
    val reason: String? = null,
    val fromTime: Long = 0L,
    val toTime: Long = 0L,
    val officialKwh: Double = 0.0,
    val mineKwh: Double = 0.0,
    val diffKwh: Double = 0.0,
    /** Разница в процентах от официального расхода. */
    val diffPercent: Double? = null,
    val officialCost: Double? = null,
    val mineCost: Double = 0.0,
    val registers: List<CompareRegister> = emptyList(),
    /** Часть расхода/стоимости моих счётчиков приблизительна. */
    val estimated: Boolean = false,
    /** Не хватает тарифа или цены зоны. */
    val missingTariff: Boolean = false,
    /** Тариф менялся внутри окна — стоимость НАРТИС приблизительна. */
    val costEstimated: Boolean = false,
    val lastReadingTime: Long = 0L,
    val notes: List<String> = emptyList(),
)

object NartisCompareBuilder {

    private const val BOUNDARY_GAP_MS = 24L * 60 * 60 * 1000
    private const val MAX_GAP_MS = 48L * 60 * 60 * 1000

    private val zone: ZoneId get() = ZoneId.systemDefault()

    /**
     * Сверка за период [fromMillis, toMillis).
     *
     * Опорные показания: A — последнее не позже начала (если оно не старше суток),
     * B — последнее не позже конца. Если показаний на границе нет, окно получается
     * шире или уже выбранного периода — это видно в карточке по фактическим датам.
     */
    fun build(
        history: List<NartisSnapshot>,
        fromMillis: Long,
        toMillis: Long,
        days: List<DayEnergy>,
        hourly: Map<Pair<String, LocalDate>, DoubleArray>,
        profiles: Map<String, DoubleArray>,
        tariffs: List<Tariff>,
        deviceIds: Collection<String>,
        deviceNames: Map<String, String> = emptyMap(),
    ): NartisCompare {
        // Битые записи с нулевым временем сдвинули бы окно в 1970 год
        val valid = history.filter { it.time > 0L }
        val last = valid.maxByOrNull { it.time }
        if (valid.size < 2 || last == null) {
            return NartisCompare(
                available = false,
                reason = "Нужно минимум два чтения НАРТИС — прочитайте счётчик ещё раз.",
                lastReadingTime = last?.time ?: 0L,
            )
        }
        if (toMillis <= fromMillis) {
            return NartisCompare(
                available = false,
                reason = "Не выбран период для сверки.",
                lastReadingTime = last.time,
            )
        }

        val sorted = valid.sortedBy { it.time }
        val before = sorted.lastOrNull { it.time <= fromMillis }
        val inside = sorted.firstOrNull { it.time in fromMillis until toMillis }
        val a = when {
            before != null && fromMillis - before.time <= BOUNDARY_GAP_MS -> before
            inside != null -> inside
            before != null && fromMillis - before.time <= MAX_GAP_MS -> before
            else -> null
        }
        if (a == null) {
            return NartisCompare(
                available = false,
                reason = "За этот период нет чтений НАРТИС.",
                lastReadingTime = last.time,
            )
        }

        val b = sorted.lastOrNull { it.time <= toMillis && it.time > a.time }
        if (b == null || b.time <= fromMillis) {
            return NartisCompare(
                available = false,
                reason = "За этот период нужно ещё одно чтение НАРТИС.",
                fromTime = a.time,
                lastReadingTime = last.time,
            )
        }

        fun delta(x: Double?, y: Double?): Double? =
            if (x != null && y != null && y >= x) y - x else null

        val dTotal = delta(a.total, b.total)
        val dT = listOf(
            delta(a.t1, b.t1),
            delta(a.t2, b.t2),
            delta(a.t3, b.t3),
        )
        val decreased = listOf(
            a.total to b.total,
            a.t1 to b.t1,
            a.t2 to b.t2,
            a.t3 to b.t3,
        ).any { (x, y) -> x != null && y != null && y < x }
        val sumRegs = dT.filterNotNull().takeIf { it.isNotEmpty() }?.sum()
        val official = dTotal ?: sumRegs
        if (official == null) {
            return NartisCompare(
                available = false,
                reason = if (decreased) {
                    "Показания НАРТИС уменьшились — счётчик заменяли или сбрасывали."
                } else {
                    "Показания НАРТИС не изменились или не прочитаны."
                },
                fromTime = a.time,
                toTime = b.time,
                lastReadingTime = last.time,
            )
        }

        val mine = EnergyWindow.consume(days, hourly, profiles, tariffs, deviceIds, a.time, b.time)
        if (mine.coveredDevices.isEmpty()) {
            return NartisCompare(
                available = false,
                reason = "Нет данных моих счётчиков за этот период.",
                fromTime = a.time,
                toTime = b.time,
                officialKwh = official,
                lastReadingTime = last.time,
            )
        }

        val notes = mutableListOf<String>()
        if (dTotal != null && sumRegs != null && abs(dTotal - sumRegs) > max(0.5, dTotal * 0.02)) {
            notes += "Общий расход НАРТИС и сумма Т1–Т3 расходятся — проверьте показания."
        }
        if (decreased) {
            notes += "Часть показаний НАРТИС уменьшилась — проверьте, не заменяли ли счётчик."
        }
        val missingIds = deviceIds.filter { it !in mine.coveredDevices }
        if (missingIds.isNotEmpty()) {
            val names = missingIds.map { deviceNames[it] ?: it }
            notes += "Нет данных по счётчикам: ${names.joinToString(", ")} — разница может быть завышена."
        }
        if (mine.estimated) {
            notes += "≈ Часть дней без почасовых данных Tuya — расход по краям окна и по зонам приблизителен."
        }
        if (official == 0.0 && mine.kwh > 0.5) {
            notes += "Показания НАРТИС не изменились, а мои счётчики показывают расход — проверьте последнее чтение."
        }

        val startDay = Instant.ofEpochMilli(a.time).atZone(zone).toLocalDate()
        val endDay = Instant.ofEpochMilli(b.time).atZone(zone).toLocalDate()
        // Официальный тариф общий; если его нет — берём тариф любого своего счётчика
        fun tariffOn(day: LocalDate): Tariff? =
            EnergyReports.tariffFor(tariffs, "", day)
                ?: deviceIds.firstNotNullOfOrNull { EnergyReports.tariffFor(tariffs, it, day) }

        val tariff = tariffOn(endDay)
        val tariffZones = tariff?.zones.orEmpty()
        var officialCost: Double? = null
        var costEstimated = false
        if (tariff != null && tariffZones.isNotEmpty()) {
            fun priceFor(index: Int): Double? = when {
                tariffZones.size == 1 -> tariffZones[0].price
                else -> tariffZones.getOrNull(index)?.price
            }
            if (dT.all { it != null }) {
                var sum = 0.0
                var ok = true
                for (i in 0..2) {
                    val price = priceFor(i)
                    if (price == null) {
                        ok = false
                        break
                    }
                    sum += dT[i]!! * price
                }
                if (ok) officialCost = sum
            } else if (dTotal != null && tariffZones.size == 1) {
                officialCost = dTotal * tariffZones[0].price
            }
            val startTariff = tariffOn(startDay)
            if (startTariff?.id != tariff.id) {
                costEstimated = true
                notes += "Тариф менялся внутри окна — стоимость НАРТИС приблизительна."
            }
        }
        val missingTariff = mine.missingTariff || (official > 0.0 && officialCost == null)
        if (official > 0.0 && officialCost == null) {
            notes += "Не хватает показаний Т1–Т3 или цен зон — стоимость НАРТИС не посчитана."
        }
        if (mine.missingTariff) {
            notes += "Нет тарифа для части расхода моих счётчиков — их стоимость неполная."
        }

        val registers = if (tariffZones.size >= 2 && dT.any { it != null }) {
            dT.mapIndexedNotNull { i, d ->
                if (i >= tariffZones.size) return@mapIndexedNotNull null
                val mineZone = mine.zones.firstOrNull { it.index == i }?.kwh ?: 0.0
                if (d == null && mineZone == 0.0) null else CompareRegister(i, d, mineZone)
            }
        } else {
            emptyList()
        }

        val diff = official - mine.kwh
        return NartisCompare(
            available = true,
            fromTime = a.time,
            toTime = b.time,
            officialKwh = official,
            mineKwh = mine.kwh,
            diffKwh = diff,
            diffPercent = if (official > 0.0) diff / official * 100.0 else null,
            officialCost = officialCost,
            mineCost = mine.cost,
            registers = registers,
            estimated = mine.estimated,
            missingTariff = missingTariff,
            costEstimated = costEstimated,
            lastReadingTime = last.time,
            notes = notes,
        )
    }
}
