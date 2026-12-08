package app.tuyacontrol.nartisreader

/** Расписание следующего чтения: ближайший «круглый» интервал, но не раньше чем через 2 минуты. */
object Schedule {

    fun nextSlot(now: Long, intervalMin: Int): Long {
        val interval = intervalMin.coerceIn(5, 240) * 60_000L
        var next = (now / interval + 1) * interval
        if (next - now < 2 * 60_000L) next += interval
        return next
    }
}
