package app.tuyacontrol.nartisreader

import java.time.LocalDate
import java.time.ZoneId

/** Итог за сутки: последнее показание минус последнее показание перед началом суток. */
data class DailyTotals(
    val date: String,
    val total: Double?,
    val t1: Double?,
    val t2: Double?,
    val t3: Double?,
    val readings: Int,
    /** Есть ли показание до начала суток: без него расход за сутки неполный. */
    val complete: Boolean,
)

object DailySummary {

    fun forDate(records: List<ReadingRecord>, date: LocalDate): DailyTotals? {
        val zone = ZoneId.systemDefault()
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val sorted = records.sortedBy { it.time }
        val inDay = sorted.filter { it.time >= start && it.time < end }
        // Опорное показание — последнее перед сутками, но не старше суток:
        // иначе разница накроет несколько дней и «расход за день» будет неверным.
        val before = sorted.lastOrNull { it.time < start && it.time >= start - 24L * 60 * 60 * 1000 }
        val baseline = before ?: inDay.firstOrNull() ?: return null
        val last = inDay.lastOrNull() ?: return null
        if (baseline.time >= last.time) return null
        return DailyTotals(
            date = date.toString(),
            total = delta(baseline.total, last.total),
            t1 = delta(baseline.t1, last.t1),
            t2 = delta(baseline.t2, last.t2),
            t3 = delta(baseline.t3, last.t3),
            readings = inDay.size,
            complete = before != null,
        )
    }

    private fun delta(from: Double?, to: Double?): Double? =
        if (from != null && to != null) (to - from).coerceAtLeast(0.0) else null
}
