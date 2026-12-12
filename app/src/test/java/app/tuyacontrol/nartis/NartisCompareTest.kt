package app.tuyacontrol.nartis

import app.tuyacontrol.energy.DayEnergy
import app.tuyacontrol.energy.EnergyWindow
import app.tuyacontrol.energy.Tariff
import app.tuyacontrol.energy.TariffZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class NartisCompareTest {

    private val day = LocalDate.of(2026, 5, 10)
    private val nextDay = day.plusDays(1)
    private val prevDay = day.minusDays(1)

    private fun time(d: LocalDate, hour: Int, minute: Int = 0): Long =
        EnergyWindow.dayStart(d) + hour * 3_600_000L + minute * 60_000L

    private fun snap(t: Long, total: Double? = null, t1: Double? = null, t2: Double? = null, t3: Double? = null) =
        NartisSnapshot(t, total, t1, t2, t3)

    private fun dayEnergy(d: LocalDate = day, id: String = "a", kwh: Double = 24.0) =
        DayEnergy(id, d, kwh, "stats", DayEnergy.HOURLY_PRESENT)

    private fun hourly(d: LocalDate = day, id: String = "a") =
        mapOf((id to d) to DoubleArray(24) { 1.0 })

    private val singleTariff = Tariff(
        deviceId = null,
        start = day.minusDays(30),
        end = null,
        zones = listOf(TariffZone(5.0, 0, 24)),
    )

    private fun build(
        history: List<NartisSnapshot>,
        from: Long = EnergyWindow.dayStart(day),
        to: Long = EnergyWindow.dayStart(nextDay),
        days: List<DayEnergy> = listOf(dayEnergy()),
        hourly: Map<Pair<String, LocalDate>, DoubleArray> = hourly(),
        profiles: Map<String, DoubleArray> = emptyMap(),
        tariffs: List<Tariff> = listOf(singleTariff),
        deviceIds: Collection<String> = listOf("a"),
        names: Map<String, String> = emptyMap(),
    ): NartisCompare = NartisCompareBuilder.build(
        history, from, to, days, hourly, profiles, tariffs, deviceIds, names,
    )

    @Test
    fun noHistoryIsUnavailable() {
        val result = build(emptyList())
        assertFalse(result.available)
        assertTrue(result.reason!!.contains("два"))
    }

    @Test
    fun oneReadingIsUnavailable() {
        val result = build(listOf(snap(time(day, 9), total = 100.0)))
        assertFalse(result.available)
        assertTrue(result.reason!!.contains("два"))
    }

    @Test
    fun counterResetIsReported() {
        val result = build(
            listOf(
                snap(time(day, 9), total = 1000.0),
                snap(time(day, 21), total = 900.0),
            ),
        )
        assertFalse(result.available)
        assertTrue(result.reason!!.contains("уменьшились"))
    }

    @Test
    fun unchangedReadingsShowWarning() {
        val result = build(
            listOf(
                snap(time(day, 9), total = 1000.0),
                snap(time(day, 21), total = 1000.0),
            ),
        )
        assertTrue(result.available)
        assertEquals(0.0, result.officialKwh, 1e-9)
        assertEquals(12.0, result.mineKwh, 1e-9)
        assertTrue(result.notes.any { it.contains("не изменились") })
    }

    @Test
    fun comparesExactWindowBetweenReadings() {
        val result = build(
            listOf(
                snap(time(day, 9), total = 100.0),
                snap(time(day, 21), total = 110.0),
            ),
        )
        assertTrue(result.available)
        assertEquals(time(day, 9), result.fromTime)
        assertEquals(time(day, 21), result.toTime)
        assertEquals(10.0, result.officialKwh, 1e-9)
        assertEquals(12.0, result.mineKwh, 1e-9)
        assertEquals(-2.0, result.diffKwh, 1e-9)
        assertEquals(-20.0, result.diffPercent!!, 1e-9)
        assertEquals(50.0, result.officialCost!!, 1e-9)
        assertEquals(60.0, result.mineCost, 1e-9)
        assertFalse(result.costEstimated)
    }

    @Test
    fun registerDeltasAndZoneCosts() {
        val threeZones = Tariff(
            deviceId = null,
            start = day.minusDays(30),
            end = null,
            zones = listOf(
                TariffZone(3.0, 0, 7),
                TariffZone(5.0, 7, 23),
                TariffZone(3.0, 23, 24),
            ),
        )
        val result = build(
            history = listOf(
                snap(time(day, 9), total = 600.0, t1 = 100.0, t2 = 200.0, t3 = 300.0),
                snap(time(day, 21), total = 630.0, t1 = 105.0, t2 = 210.0, t3 = 315.0),
            ),
            tariffs = listOf(threeZones),
        )
        assertTrue(result.available)
        assertEquals(30.0, result.officialKwh, 1e-9)
        assertEquals(12.0, result.mineKwh, 1e-9)
        assertEquals(110.0, result.officialCost!!, 1e-9) // 5·3 + 10·5 + 15·3
        assertEquals(listOf(0, 1, 2), result.registers.map { it.index })
        assertEquals(listOf(5.0, 10.0, 15.0), result.registers.map { it.officialKwh })
        assertEquals(0.0, result.registers[0].mineKwh, 1e-9)
        assertEquals(12.0, result.registers[1].mineKwh, 1e-9)
        assertEquals(0.0, result.registers[2].mineKwh, 1e-9)
    }

    @Test
    fun readingBeforePeriodMakesWindowWider() {
        val result = build(
            history = listOf(
                snap(time(prevDay, 23), total = 100.0),
                snap(time(day, 10), total = 110.0),
            ),
            days = listOf(dayEnergy(prevDay), dayEnergy(day)),
            hourly = hourly(prevDay) + hourly(day),
        )
        assertTrue(result.available)
        assertEquals(time(prevDay, 23), result.fromTime)
        assertEquals(time(day, 10), result.toTime)
        assertEquals(10.0, result.officialKwh, 1e-9)
        assertEquals(11.0, result.mineKwh, 1e-9) // 23:00–10:00
    }

    @Test
    fun tariffChangeInsideWindowIsEstimated() {
        val oldTariff = singleTariff.copy(id = 1L, end = prevDay)
        val newTariff = singleTariff.copy(id = 2L, start = day)
        val result = build(
            history = listOf(
                snap(time(prevDay, 23), total = 100.0),
                snap(time(day, 10), total = 110.0),
            ),
            days = listOf(dayEnergy(prevDay), dayEnergy(day)),
            hourly = hourly(prevDay) + hourly(day),
            tariffs = listOf(oldTariff, newTariff),
        )
        assertTrue(result.available)
        assertTrue(result.costEstimated)
        assertTrue(result.notes.any { it.contains("Тариф менялся") })
    }

    @Test
    fun missingMeterIsNoted() {
        val result = build(
            history = listOf(
                snap(time(day, 9), total = 100.0),
                snap(time(day, 21), total = 110.0),
            ),
            deviceIds = listOf("a", "b"),
            names = mapOf("b" to "Кухня"),
        )
        assertTrue(result.available)
        assertTrue(result.notes.any { it.contains("Кухня") })
    }

    @Test
    fun noMeterDataIsUnavailable() {
        val result = build(
            history = listOf(
                snap(time(day, 9), total = 100.0),
                snap(time(day, 21), total = 110.0),
            ),
            days = emptyList(),
            hourly = emptyMap(),
        )
        assertFalse(result.available)
        assertTrue(result.reason!!.contains("моих счётчиков"))
    }

    @Test
    fun periodWithoutReadingsIsUnavailable() {
        val result = build(
            history = listOf(
                snap(time(day.minusDays(10), 9), total = 100.0),
                snap(time(day.minusDays(9), 21), total = 110.0),
            ),
        )
        assertFalse(result.available)
        assertTrue(result.reason!!.contains("нет чтений"))
    }

    @Test
    fun needsSecondReadingInsidePeriod() {
        val result = build(
            history = listOf(
                snap(time(day, 7), total = 90.0),
                snap(time(day, 8), total = 100.0),
            ),
            from = time(day, 8),
            to = time(day, 9),
        )
        assertFalse(result.available)
        assertTrue(result.reason!!.contains("ещё одно чтение"))
    }

    @Test
    fun partialReadingsFallBackToRegisterSum() {
        val result = build(
            history = listOf(
                snap(time(day, 9), t1 = 100.0, t2 = 200.0, t3 = 300.0),
                snap(time(day, 21), t1 = 105.0, t2 = 210.0, t3 = 315.0),
            ),
            tariffs = listOf(
                singleTariff.copy(
                    zones = listOf(
                        TariffZone(3.0, 0, 7),
                        TariffZone(5.0, 7, 23),
                        TariffZone(3.0, 23, 24),
                    ),
                ),
            ),
        )
        assertTrue(result.available)
        assertEquals(30.0, result.officialKwh, 1e-9)
        assertNotNull(result.officialCost)
        assertEquals(110.0, result.officialCost!!, 1e-9)
    }
}
