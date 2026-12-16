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
        val temps = mapOf(
            "dev1" to RoomTemp(21.5, stale = false),
            "dev2" to RoomTemp(19.0, stale = true),
            "dev4" to RoomTemp(25.0, stale = false),
        )

        val result = buildWidgetRooms(floors, settings) { temps[it] }

        assertEquals(listOf("a", "c", "d", "e"), result.map { it.id })
        assertEquals("Спальня", result[0].name)
        assertEquals(21.5, result[0].value!!, 1e-9)
        assertEquals(false, result[0].stale)
        assertEquals("Комната 3", result[1].name)
        assertEquals(19.0, result[1].value!!, 1e-9)
        assertTrue(result[1].stale)
        assertNull(result[2].value)
        assertEquals("Летняя кухня", result[3].name)
        assertEquals(25.0, result[3].value!!, 1e-9)
    }

    @Test
    fun roomsWithoutSensorAreSkippedEntirely() {
        val result = buildWidgetRooms(floors, emptyMap()) { RoomTemp(21.0, false) }
        assertTrue(result.isEmpty())
    }

    private fun rooms(n: Int) =
        (1..n).map { WidgetRoom("r$it", "Комната $it", null, false) }

    @Test
    fun columnsAreBalanced() {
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
        splitWidgetColumns(rooms(12)).let {
            assertEquals(6, it.first.size)
            assertEquals(6, it.second.size)
        }
        splitWidgetColumns(rooms(14)).let {
            assertEquals(6, it.first.size)
            assertEquals(6, it.second.size)
        }
    }
}
