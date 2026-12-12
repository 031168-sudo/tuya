package app.tuyacontrol.energy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class EnergyWindowTest {

    private val day = LocalDate.of(2026, 5, 10)
    private val nextDay = day.plusDays(1)

    private fun at(d: LocalDate, hour: Int, minute: Int = 0): Long =
        EnergyWindow.dayStart(d) + hour * 3_600_000L + minute * 60_000L

    private fun tariff(vararg zones: TariffZone) = Tariff(
        deviceId = null,
        start = day.minusDays(30),
        end = null,
        zones = zones.toList(),
    )

    private val single = tariff(TariffZone(5.0, 0, 24))

    private fun consume(
        days: List<DayEnergy>,
        hourly: Map<Pair<String, LocalDate>, DoubleArray> = emptyMap(),
        profiles: Map<String, DoubleArray> = emptyMap(),
        tariffs: List<Tariff> = listOf(single),
        from: Long,
        to: Long,
    ): WindowEnergy = EnergyWindow.consume(
        days, hourly, profiles, tariffs, listOf("a"), from, to,
    )

    private fun fullDay(kwh: Double = 24.0) =
        DayEnergy("a", day, kwh, "stats", DayEnergy.HOURLY_PRESENT)

    @Test
    fun partialHourIsCountedByShare() {
        val result = consume(
            days = listOf(fullDay()),
            hourly = mapOf(("a" to day) to DoubleArray(24) { 1.0 }),
            from = at(day, 10, 30),
            to = at(day, 11, 30),
        )
        assertEquals(1.0, result.kwh, 1e-9)
        assertEquals(5.0, result.cost, 1e-9)
        assertEquals(setOf("a"), result.coveredDevices)
        assertEquals(1, result.zones.size)
        assertEquals(1.0, result.zones[0].kwh, 1e-9)
        assertFalse(result.estimated)
        assertFalse(result.missingTariff)
    }

    @Test
    fun windowCrossesMidnight() {
        val result = consume(
            days = listOf(fullDay(), fullDay().copy(day = nextDay)),
            hourly = mapOf(
                ("a" to day) to DoubleArray(24) { 1.0 },
                ("a" to nextDay) to DoubleArray(24) { 1.0 },
            ),
            from = at(day, 22, 30),
            to = at(nextDay, 1, 30),
        )
        assertEquals(3.0, result.kwh, 1e-9)
        assertEquals(15.0, result.cost, 1e-9)
        assertEquals(setOf("a"), result.coveredDevices)
    }

    @Test
    fun fullDayWithoutHourlySingleZoneIsExact() {
        val result = consume(
            days = listOf(fullDay().copy(hourly = DayEnergy.HOURLY_NONE)),
            from = EnergyWindow.dayStart(day),
            to = EnergyWindow.dayStart(nextDay),
        )
        assertEquals(24.0, result.kwh, 1e-9)
        assertEquals(120.0, result.cost, 1e-9)
        assertFalse(result.estimated)
    }

    @Test
    fun fullDayWithoutHourlyMultiZoneIsEstimated() {
        val zones = tariff(
            TariffZone(3.0, 0, 7),
            TariffZone(5.0, 7, 23),
            TariffZone(3.0, 23, 24),
        )
        val result = consume(
            days = listOf(fullDay().copy(hourly = DayEnergy.HOURLY_NONE)),
            tariffs = listOf(zones),
            from = EnergyWindow.dayStart(day),
            to = EnergyWindow.dayStart(nextDay),
        )
        assertEquals(24.0, result.kwh, 1e-9)
        // 7 ч по 3 ₽ + 16 ч по 5 ₽ + 1 ч по 3 ₽
        assertEquals(104.0, result.cost, 1e-9)
        assertEquals(listOf(0, 1, 2), result.zones.map { it.index })
        assertTrue(result.estimated)
    }

    @Test
    fun averageProfileUsedWithoutHourly() {
        val profile = DoubleArray(24).also { it[10] = 1.0 }
        val result = consume(
            days = listOf(fullDay().copy(hourly = DayEnergy.HOURLY_NONE)),
            profiles = mapOf("a" to profile),
            from = at(day, 10),
            to = at(day, 11),
        )
        assertEquals(24.0, result.kwh, 1e-9)
        assertEquals(120.0, result.cost, 1e-9)
        assertTrue(result.estimated)
    }

    @Test
    fun missingTariffIsReported() {
        val result = consume(
            days = listOf(fullDay().copy(hourly = DayEnergy.HOURLY_NONE)),
            tariffs = emptyList(),
            from = EnergyWindow.dayStart(day),
            to = EnergyWindow.dayStart(nextDay),
        )
        assertEquals(24.0, result.kwh, 1e-9)
        assertEquals(0.0, result.cost, 1e-9)
        assertTrue(result.missingTariff)
        assertTrue(result.zones.isEmpty())
    }

    @Test
    fun noDaysMeansNoCoverage() {
        val result = consume(
            days = emptyList(),
            from = at(day, 10),
            to = at(day, 11),
        )
        assertEquals(0.0, result.kwh, 1e-9)
        assertTrue(result.coveredDevices.isEmpty())
    }
}
