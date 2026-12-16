package app.tuyacontrol.widget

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
    fun barProgressFromZeroToSetpoint() {
        assertEquals(0, widgetBarProgress(22.0, null)) // нет уставки — движка нет
        assertEquals(0, widgetBarProgress(null, 25.0)) // нет показания — движка нет
        assertEquals(0, widgetBarProgress(22.0, 0.0)) // некорректная уставка
        assertEquals(60, widgetBarProgress(15.0, 25.0))
        assertEquals(100, widgetBarProgress(30.0, 25.0)) // выше уставки — край
        assertEquals(1, widgetBarProgress(0.0, 25.0)) // 0° — у левого края, но виден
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
