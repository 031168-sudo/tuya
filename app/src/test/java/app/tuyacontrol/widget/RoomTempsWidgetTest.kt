package app.tuyacontrol.widget

import app.tuyacontrol.DeviceUi
import app.tuyacontrol.cloud.DpSpec
import app.tuyacontrol.data.MmRect
import app.tuyacontrol.data.PlanFloor
import app.tuyacontrol.data.PlanRoom
import app.tuyacontrol.data.RoomSetting
import app.tuyacontrol.ui.RoomTemp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomTempsWidgetTest {

    private fun room(id: String, name: String) =
        PlanRoom(id, name, MmRect(0f, 0f, 1000f, 1000f), 1.0)

    private fun floor(id: String, title: String, vararg rooms: PlanRoom) =
        PlanFloor(
            id = id,
            title = title,
            width = 1000f,
            height = 1000f,
            rooms = rooms.toList(),
            terraces = emptyList(),
            walls = emptyList(),
            doors = emptyList(),
            windows = emptyList(),
        )

    private val floors = listOf(
        floor("floor1", "1-й этаж", room("a", "Комната 1"), room("b", "Комната 2"), room("c", "Комната 3")),
        floor("floor2", "2-й этаж", room("d", "Комната 6")),
        floor("building", "Летняя кухня", room("e", "Летняя кухня")),
    )

    @Test
    fun flatListOfAllFloorsWithSensorOnly() {
        val settings = mapOf(
            "a" to RoomSetting(name = "Спальня", deviceId = "dev1"),
            "b" to RoomSetting(name = "Без датчика"),
            "c" to RoomSetting(deviceId = "dev2"),
            "d" to RoomSetting(deviceId = "dev3"), // датчик есть, данных сейчас нет
            "e" to RoomSetting(name = "Летняя кухня", deviceId = "dev4"),
        )
        val readings = mapOf(
            "dev1" to WidgetReading(RoomTemp(21.5, stale = false), 25.0),
            "dev2" to WidgetReading(RoomTemp(19.0, stale = true), null),
            "dev4" to WidgetReading(RoomTemp(25.0, stale = false), 30.0),
        )

        val result = buildWidgetRooms(floors, settings) { readings[it] }

        assertEquals(listOf("a", "c", "d", "e"), result.map { it.id })
        assertEquals("Спальня", result[0].name)
        assertEquals(21.5, result[0].value!!, 1e-9)
        assertEquals(false, result[0].stale)
        assertEquals(25.0, result[0].setpoint!!, 1e-9)
        assertEquals("Комната 3", result[1].name)
        assertEquals(19.0, result[1].value!!, 1e-9)
        assertTrue(result[1].stale)
        assertNull(result[1].setpoint)
        assertNull(result[2].value)
        assertNull(result[2].setpoint)
        assertEquals("Летняя кухня", result[3].name)
        assertEquals(25.0, result[3].value!!, 1e-9)
        assertEquals(30.0, result[3].setpoint!!, 1e-9)
    }

    @Test
    fun barOnlyForSetpoint() {
        assertEquals(-1, widgetBarLevel(22.0, null)) // нет уставки — движка нет
        assertEquals(-1, widgetBarLevel(null, 25.0)) // нет показания — движка нет
        assertEquals(-1, widgetBarLevel(22.0, 0.0)) // некорректная уставка
        assertEquals(12, widgetBarLevel(15.0, 25.0))
        assertEquals(20, widgetBarLevel(30.0, 25.0)) // выше уставки — правый край
        assertEquals(0, widgetBarLevel(0.0, 25.0)) // 0° — левый край, кружок целиком
    }

    @Test
    fun setpointOnlyForThermostats() {
        val sensor = DeviceUi(
            id = "sensor-1",
            name = "Датчик",
            online = true,
            productName = "Temperature and Humidity",
            category = "wsdcg",
            status = mapOf("va_temperature" to 32, "maxtemp_set" to 250, "mintemp_set" to 50),
            spec = mapOf(
                "va_temperature" to DpSpec("va_temperature", "Integer", scale = 1),
                "maxtemp_set" to DpSpec("maxtemp_set", "Integer", writable = true),
                "mintemp_set" to DpSpec("mintemp_set", "Integer", writable = true),
            ),
        )
        assertNull(widgetSetpoint(sensor))
        // Даже без признака датчика порог тревоги maxtemp_set не должен считаться уставкой
        assertNull(widgetSetpoint(sensor.copy(category = "zigbee", productName = "TS0201", name = "Датчик 2")))

        val thermostat = DeviceUi(
            id = "thermo-1",
            name = "Обогреватель",
            online = true,
            productName = "TC02W-Thermostat",
            category = "wk",
            status = mapOf("real_temp" to 32, "set_temp" to 250),
            spec = mapOf(
                "real_temp" to DpSpec("real_temp", "Integer", scale = 1),
                "set_temp" to DpSpec("set_temp", "Integer", scale = 1, writable = true),
            ),
        )
        assertEquals(25.0, widgetSetpoint(thermostat)!!, 1e-9)

        val tuyaThermostat = thermostat.copy(
            productName = "Thermostat",
            status = mapOf("temp_current" to 200, "temp_set" to 230),
            spec = mapOf("temp_set" to DpSpec("temp_set", "Integer", scale = 1, writable = true)),
        )
        assertEquals(23.0, widgetSetpoint(tuyaThermostat)!!, 1e-9)
    }

    @Test
    fun roomIconsMatchNames() {
        assertEquals(RoomIcon.LIVING, roomIcon("Гостиная"))
        assertEquals(RoomIcon.BED, roomIcon("Спальня"))
        assertEquals(RoomIcon.BED, roomIcon("Спальня2"))
        assertEquals(RoomIcon.KITCHEN, roomIcon("Кухня"))
        assertEquals(RoomIcon.BATH, roomIcon("Ванная"))
        assertEquals(RoomIcon.DOOR, roomIcon("Коридор"))
        assertEquals(RoomIcon.SUMMER, roomIcon("Летняя кухня"))
        assertEquals(RoomIcon.ROOM, roomIcon("Федина"))
        assertEquals(RoomIcon.ROOM, roomIcon("Танина"))
        assertEquals(RoomIcon.ROOM, roomIcon("Колина"))
    }

    @Test
    fun weatherIconsFromForecast() {
        assertEquals(WeatherIcon.SUN, weatherIcon(0, isDay = true))
        assertEquals(WeatherIcon.MOON, weatherIcon(0, isDay = false))
        assertEquals(WeatherIcon.PARTLY, weatherIcon(2, isDay = true))
        assertEquals(WeatherIcon.CLOUD, weatherIcon(3, isDay = true))
        assertEquals(WeatherIcon.FOG, weatherIcon(45, isDay = true))
        assertEquals(WeatherIcon.RAIN, weatherIcon(61, isDay = true))
        assertEquals(WeatherIcon.SNOW, weatherIcon(71, isDay = true))
        assertEquals(WeatherIcon.THUNDER, weatherIcon(95, isDay = true))
        assertNull(weatherIcon(null, isDay = true))
        assertNull(weatherIcon(-1, isDay = true))
    }

    @Test
    fun roomsWithoutSensorAreSkippedEntirely() {
        val result = buildWidgetRooms(floors, emptyMap()) { WidgetReading(RoomTemp(21.0, false), null) }
        assertTrue(result.isEmpty())
    }

    private fun rooms(n: Int) =
        (1..n).map { WidgetRoom("r$it", "Комната $it", null, false, null) }

    @Test
    fun columnsAreBalancedFivePerColumn() {
        splitWidgetColumns(rooms(10)).let {
            assertEquals(5, it.first.size)
            assertEquals(5, it.second.size)
            assertEquals("r1", it.first.first().id)
            assertEquals("r6", it.second.first().id)
        }
        splitWidgetColumns(rooms(9)).let {
            assertEquals(5, it.first.size)
            assertEquals(4, it.second.size)
        }
        splitWidgetColumns(rooms(1)).let {
            assertEquals(1, it.first.size)
            assertEquals(0, it.second.size)
        }
    }
}
