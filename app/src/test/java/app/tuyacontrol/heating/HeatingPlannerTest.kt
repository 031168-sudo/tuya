package app.tuyacontrol.heating

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeatingPlannerTest {

    private val prices = HourPrices.default()

    @Test
    fun comfortIsKeptAndPlanIsCheaper() {
        for (tout in listOf(-20.0, -5.0, 5.0)) {
            for (zone in HeatingSettings.defaults().zones) {
                val p = HeatingPlanner.plan(zone, prices, DoubleArray(48) { tout })
                assertEquals("${zone.name} $tout: комфорт", 0, p.shortSteps)
                assertTrue("${zone.name} $tout: дешевле", p.cost <= p.baselineCost + 0.01)
                assertTrue("${zone.name} $tout: не выше максимума", p.temps.all { it <= zone.maxTemp + 1e-6 })
            }
        }
    }

    @Test
    fun peakHoursAreAvoided() {
        val hall = HeatingSettings.defaults().zones.first { it.id == "hall" }
        val p = HeatingPlanner.plan(hall, prices, DoubleArray(48) { -5.0 })
        // Коридор: в пиковые часы не греем совсем, основная энергия — ночью
        assertEquals(0.0, p.kwhByZone[0], 0.01)
        assertTrue(p.kwhByZone[1] > p.kwhByZone[2])
    }

    @Test
    fun setpointsFollowThermostatStep() {
        val bedroom = HeatingSettings.defaults().zones.first()
        val p = HeatingPlanner.plan(bedroom, prices, DoubleArray(48) { -10.0 }, step = 1.0)
        assertTrue(p.setpoints.all { it == Math.round(it).toDouble() })
        // В пик 7–10 уставка не выше нижней границы (22°), если не догреваем
        assertTrue(p.setpoints[7] <= 22.0)
    }

    @Test
    fun convectorDoesNotHeatInPeakWhenBanned() {
        val conv = HeatZone("c", "Конвектор", windows = listOf(ComfortWindow(0, 0, 21.0)), baseTemp = 16.0,
            maxTemp = 21.0, powerKw = 2.0, heatRate = 3.0, lossRate = 0.04)
        val p = HeatingPlanner.plan(conv, prices, DoubleArray(48) { 0.0 }, step = 1.0, peakBan = true)
        for (h in 0 until 24) if (prices.peak[h]) {
            assertTrue("$h:00 в пик не греем", (0 until 4).all { p.heat[h * 4 + it] == 0.0 })
        }
        // Сразу после пика — включение, догрев нехваткой мощности не считается
        assertTrue(p.heat[21 * 4] > 0.0)
        assertEquals(0, p.shortSteps)
    }

    @Test
    fun setpointsAccountForHysteresis() {
        val bedroom = HeatingSettings.defaults().zones.first()
        val p0 = HeatingPlanner.plan(bedroom.copy(hysteresis = 0.0), prices, DoubleArray(48) { -10.0 }, step = 1.0)
        val p1 = HeatingPlanner.plan(bedroom.copy(hysteresis = 1.0), prices, DoubleArray(48) { -10.0 }, step = 1.0)
        for (h in 0 until 24) {
            // Термостат догревает на гистерезис выше уставки — уставка не выше, чем без гистерезиса,
            // и не ниже границы комфорта (низ полосы)
            assertTrue("$h", p1.setpoints[h] <= p0.setpoints[h])
            assertTrue("$h", p1.setpoints[h] >= 18.0)
        }
    }

    @Test
    fun noHeatStorageKeepsBaseOutsideWindow() {
        val hall = HeatingSettings.defaults().zones.first { it.id == "hall" }.copy(storeHeat = false, heatRate = 5.0)
        val p = HeatingPlanner.plan(hall, prices, DoubleArray(48) { 5.0 })
        // Ночью коридор не «заряжаем»: до 9 утра не выше дежурной + 1°
        for (k in 0..36) assertTrue("шаг $k: ${p.temps[k]}", p.temps[k] <= hall.baseTemp + 1.0 + 1e-6)
        assertEquals(0, p.shortSteps)
    }

    @Test
    fun coldRoomStartsHeatingFromActualTemperature() {
        val kitchen = HeatZone(
            "kitchen", "Кухня", baseTemp = 10.0, maxTemp = 11.0,
            powerKw = 1.5, heatRate = 0.9, lossRate = 0.03,
        )
        val p = HeatingPlanner.plan(
            kitchen, prices, DoubleArray(48) { 0.0 }, step = 1.0,
            peakBan = true, onOff = true, startTemp = 6.0, startHour = 21,
        )
        assertEquals(6.0, p.temps[0], 0.001)
        assertTrue("сразу включает нагрев", p.heat[0] > 0.0)
        assertTrue("догревает до нижней границы", p.temps.any { it >= 10.0 - 1e-6 })
    }

    @Test
    fun weakHeaterDoesNotGiveUpAtLowerBound() {
        val kitchen = HeatZone(
            "kitchen", "Кухня",
            windows = listOf(ComfortWindow(10, 17, 22.0), ComfortWindow(21, 1, 22.0)),
            baseTemp = 18.0, maxTemp = 25.0,
            powerKw = 2.0, heatRate = 0.2, lossRate = 0.025,
        )
        val p = HeatingPlanner.plan(
            kitchen, prices, DoubleArray(48) { -2.0 }, step = 1.0,
            onOff = true, startTemp = 18.0, startHour = 17,
        )
        assertTrue("план не держит комфорт", HeatingPlanner.isUnsafe(p))
        assertTrue("температура не залипает на нижней границе", p.temps.min() < 14.5)
        fun rel(hour: Int) = Math.floorMod(hour - p.startHour, 24)
        for (h in 10 until 17) {
            assertTrue(
                "$h:00 — нагрев в утреннем окне",
                (0 until HeatingPlanner.STEPS_PER_HOUR).any { p.heat[rel(h) * 4 + it] > 0 },
            )
        }
    }

    @Test
    fun unsafePlanFallsBackToComfortWindows() {
        val kitchen = HeatZone(
            "kitchen", "Кухня",
            windows = listOf(ComfortWindow(10, 17, 22.0), ComfortWindow(21, 1, 22.0)),
            baseTemp = 18.0, maxTemp = 25.0,
            powerKw = 2.0, heatRate = 0.2, lossRate = 0.025,
        )
        val p = HeatingPlanner.plan(
            kitchen, prices, DoubleArray(48) { -2.0 }, step = 1.0,
            onOff = true, startTemp = 18.0, startHour = 17,
        )
        val safe = HeatingPlanner.deployPlan(p)
        assertEquals(22.0, safe.setpoints[10], 0.001)
        assertEquals(22.0, safe.setpoints[21], 0.001)
        assertEquals(18.0, safe.setpoints[18], 0.001)
        val events = HeatingPlanner.onOffEvents(safe)
        assertTrue(events.contains(10 * 60 to true))
        assertTrue(events.contains(17 * 60 to false))
        assertTrue(events.contains(21 * 60 to true))
        assertTrue(events.contains(1 * 60 to false))
        // Разовая команда: в 17:13 греть не нужно, в 10:30 — нужно
        assertTrue(!HeatingPlanner.desiredOnNow(safe, 17 * 60 + 13))
        assertTrue(HeatingPlanner.desiredOnNow(safe, 10 * 60 + 30))
    }

    @Test
    fun comfortWindowAcrossMidnight() {
        val w = ComfortWindow(23, 11, 23.0)
        assertTrue(w.covers(23) && w.covers(0) && w.covers(10))
        assertTrue(!w.covers(11) && !w.covers(22))
        assertTrue(ComfortWindow(0, 0, 22.0).covers(15))
    }

    @Test
    fun dutyZoneDoesNotStoreHeat() {
        val z = HeatZone("hall", "Коридор", baseTemp = 10.0, maxTemp = 25.0, storeHeat = null)
        val d = z.dutyPlanZone()
        assertFalse(d.storeHeat ?: true)
        assertEquals(11.0, d.maxTemp, 0.001)
        assertTrue("в дежурстве греем и в пик", d.peakHeat)
    }

    @Test
    fun baselineStartsFromActualTemperatureAndHour() {
        val z = HeatZone(
            "duty", "Дежурство", baseTemp = 10.0, maxTemp = 11.0,
            powerKw = 1.5, heatRate = 2.0, lossRate = 0.04, storeHeat = false,
        )
        val cold = HeatingPlanner.plan(z, prices, DoubleArray(48) { -5.0 }, startTemp = 5.0, startHour = 17)
        val warm = HeatingPlanner.plan(z, prices, DoubleArray(48) { -5.0 }, startTemp = 11.0, startHour = 17)
        // Холодная зона требует больше энергии и в базовом расчёте, а не только в оптимизированном
        assertTrue(cold.baselineKwh > warm.baselineKwh + 0.1)
    }
}
