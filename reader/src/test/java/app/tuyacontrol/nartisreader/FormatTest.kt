package app.tuyacontrol.nartisreader

import app.tuyacontrol.nartis.MeterReading
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatTest {

    private fun reading() = MeterReading(
        totalKwh = 12345.67,
        t1Kwh = 5000.12,
        t2Kwh = 4000.23,
        t3Kwh = 3345.32,
        powerW = 1250.0,
        voltageA = 230.1,
        voltageB = 229.8,
        voltageC = 230.5,
        currentA = 5.4,
        currentB = 5.2,
        currentC = 5.6,
        neutralCurrent = 0.1,
        frequency = 50.01,
        serial = null,
        withPassword = true,
    )

    @Test
    fun readingMessageHasMainValues() {
        val (title, body) = MessageFormat.reading(reading(), 0L, manual = false)
        assertTrue(title.contains("12"))
        assertTrue(body.contains("Т1"))
        assertTrue(body.contains("кВт"))
        assertTrue(body.contains("Напряжение"))
        assertFalse(body.contains("null"))
    }

    @Test
    fun numberUsesRussianComma() {
        assertTrue(MessageFormat.number(12345.67).contains("345,67"))
        assertTrue(MessageFormat.kwh(12345.67).contains("кВт·ч"))
    }

    @Test
    fun manualReadingIsMarked() {
        val (_, body) = MessageFormat.reading(reading(), 0L, manual = true)
        assertTrue(body.startsWith("По запросу"))
    }

    @Test
    fun dailyMessageHasConsumption() {
        val totals = DailyTotals(
            date = "2026-12-07",
            total = 14.23,
            t1 = 5.2,
            t2 = 4.0,
            t3 = 5.03,
            readings = 48,
            complete = true,
        )
        val (title, body) = MessageFormat.daily(totals)
        assertTrue(title.contains("07.12"))
        assertTrue(body.contains("14,23"))
        assertTrue(body.contains("Показаний за день: 48"))
    }
}
