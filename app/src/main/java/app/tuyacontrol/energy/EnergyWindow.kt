package app.tuyacontrol.energy

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Расход и стоимость за произвольный интервал [fromMillis, toMillis).
 *
 * Нужен для сверки с счётчиком НАРТИС: его показания снимаются не в полночь,
 * поэтому сравнивать надо не календарные сутки, а точное окно между чтениями.
 */
data class WindowEnergy(
    val kwh: Double,
    val cost: Double,
    val zones: List<ZoneTotal>,
    val missingTariff: Boolean,
    /** Расход или распределение по зонам получены приблизительно. */
    val estimated: Boolean,
    /** Устройства, по которым в окне были суточные данные. */
    val coveredDevices: Set<String> = emptySet(),
)

object EnergyWindow {

    private val zone: ZoneId get() = ZoneId.systemDefault()

    fun dayStart(day: LocalDate): Long =
        day.atStartOfDay(zone).toInstant().toEpochMilli()

    /** Начало первого дня и начало дня после последнего: интервал [from, to). */
    fun range(from: LocalDate, to: LocalDate): Pair<Long, Long> =
        dayStart(from) to dayStart(to.plusDays(1))

    fun consume(
        days: List<DayEnergy>,
        hourly: Map<Pair<String, LocalDate>, DoubleArray>,
        profiles: Map<String, DoubleArray>,
        tariffs: List<Tariff>,
        deviceIds: Collection<String>,
        fromMillis: Long,
        toMillis: Long,
    ): WindowEnergy {
        if (deviceIds.isEmpty() || toMillis <= fromMillis) {
            return WindowEnergy(0.0, 0.0, emptyList(), false, false)
        }
        val ids = deviceIds.toSet()
        val byKey = days.filter { it.deviceId in ids }.associateBy { it.deviceId to it.day }
        val fromDay = Instant.ofEpochMilli(fromMillis).atZone(zone).toLocalDate()
        val toDay = Instant.ofEpochMilli(toMillis - 1).atZone(zone).toLocalDate()

        var totalKwh = 0.0
        var totalCost = 0.0
        var missingTariff = false
        var estimated = false
        val covered = HashSet<String>()
        val zoneKwh = HashMap<Int, Double>()
        val zoneCost = HashMap<Int, Double>()

        var day = fromDay
        while (!day.isAfter(toDay)) {
            val dStart = dayStart(day)
            val dEnd = dayStart(day.plusDays(1))
            val overlapStart = max(dStart, fromMillis)
            val overlapEnd = min(dEnd, toMillis)
            if (overlapEnd > overlapStart) {
                // Границы часов — по местному времени; на обычных днях это ровно 24 часа.
                val hourBounds = LongArray(25) { h ->
                    if (h == 24) dEnd
                    else day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
                }
                for (id in ids) {
                    val de = byKey[id to day] ?: continue
                    covered += id
                    if (de.kwh <= 0.0) continue

                    val exact = hourly[id to day]?.takeIf { it.sum() > 0.0 }
                    val share = exact?.let { arr ->
                        val sum = arr.sum()
                        DoubleArray(24) { arr[it] / sum }
                    } ?: profiles[id]?.let { arr ->
                        val sum = arr.sum()
                        if (sum > 0.0) DoubleArray(24) { arr[it] / sum } else null
                    } ?: DoubleArray(24) { 1.0 / 24.0 }

                    val tariff = EnergyReports.tariffFor(tariffs, id, day)
                    val fullDay = overlapStart == dStart && overlapEnd == dEnd
                    if (exact == null && (!fullDay || (tariff?.zones?.size ?: 0) > 1)) {
                        estimated = true
                    }
                    if (exact != null) {
                        val diff = abs(exact.sum() - de.kwh)
                        if (diff > max(0.05, de.kwh * 0.05)) estimated = true
                    }

                    for (h in 0 until 24) {
                        val hourMs = hourBounds[h + 1] - hourBounds[h]
                        if (hourMs <= 0L) continue
                        val hourStart = max(hourBounds[h], overlapStart)
                        val hourEnd = min(hourBounds[h + 1], overlapEnd)
                        if (hourEnd <= hourStart) continue
                        val kwh = de.kwh * share[h] * (hourEnd - hourStart).toDouble() / hourMs
                        if (kwh <= 0.0) continue
                        totalKwh += kwh
                        val zoneIndex = tariff?.zoneAt(h)
                        val price = zoneIndex?.let { tariff?.zones?.getOrNull(it)?.price }
                        if (zoneIndex == null || price == null) {
                            missingTariff = true
                        } else {
                            totalCost += kwh * price
                            zoneKwh[zoneIndex] = (zoneKwh[zoneIndex] ?: 0.0) + kwh
                            zoneCost[zoneIndex] = (zoneCost[zoneIndex] ?: 0.0) + kwh * price
                        }
                    }
                }
            }
            day = day.plusDays(1)
        }

        val zones = zoneKwh.entries
            .sortedBy { it.key }
            .map { (index, kwh) -> ZoneTotal(index, kwh, zoneCost[index] ?: 0.0) }
        return WindowEnergy(
            kwh = totalKwh,
            cost = totalCost,
            zones = zones,
            missingTariff = missingTariff,
            estimated = estimated,
            coveredDevices = covered,
        )
    }
}
