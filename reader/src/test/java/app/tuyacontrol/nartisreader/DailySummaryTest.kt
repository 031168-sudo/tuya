package app.tuyacontrol.nartisreader

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DailySummaryTest {

    private fun record(time: Long, total: Double) = ReadingRecord(
        time = time,
        total = total,
        t1 = null,
        t2 = null,
        t3 = null,
        power = null,
        voltageA = null,
        voltageB = null,
        voltageC = null,
        currentA = null,
        currentB = null,
        currentC = null,
        neutralCurrent = null,
        frequency = null,
    )

    private fun at(date: LocalDate, hour: Int, minute: Int): Long =
        date.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun countsFromLastReadingOfPreviousDay() {
        val date = LocalDate.of(2026, 12, 7)
        val records = listOf(
            record(at(date.minusDays(1), 23, 50), 100.0),
            record(at(date, 0, 10), 101.0),
            record(at(date, 23, 50), 110.0),
        )
        val totals = DailySummary.forDate(records, date)
        assertEquals(10.0, totals!!.total!!, 0.0001)
        assertTrue(totals.complete)
        assertEquals(2, totals.readings)
    }

    @Test
    fun dayWithoutBaselineIsIncomplete() {
        val date = LocalDate.of(2026, 12, 7)
        val records = listOf(
            record(at(date, 10, 0), 200.0),
            record(at(date, 20, 0), 205.0),
        )
        val totals = DailySummary.forDate(records, date)
        assertEquals(5.0, totals!!.total!!, 0.0001)
        assertFalse(totals.complete)
    }

    @Test
    fun singleReadingGivesNothing() {
        val date = LocalDate.of(2026, 12, 7)
        val records = listOf(record(at(date, 10, 0), 200.0))
        assertNull(DailySummary.forDate(records, date))
    }
}
