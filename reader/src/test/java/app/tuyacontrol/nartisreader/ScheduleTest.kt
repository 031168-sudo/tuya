package app.tuyacontrol.nartisreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTest {

    @Test
    fun nextSlotIsOnIntervalBoundary() {
        val now = 1_700_000_123_456L
        val interval = 30 * 60_000L
        val next = Schedule.nextSlot(now, 30)
        assertEquals(0L, next % interval)
        assertTrue(next - now in 2 * 60_000L..32 * 60_000L)
    }

    @Test
    fun tooCloseToBoundaryMovesToNextOne() {
        val interval = 30 * 60_000L
        val now = 1_700_000_123_456L
        val boundary = (now / interval + 1) * interval
        val oneMinuteBefore = boundary - 60_000L
        assertEquals(boundary + interval, Schedule.nextSlot(oneMinuteBefore, 30))
    }

    @Test
    fun topicsLookLikeSecrets() {
        val a = Settings.newDataTopic()
        val b = Settings.newDataTopic()
        assertTrue(Settings.validTopic(a))
        assertTrue(Settings.validTopic(b))
        assertNotEquals(a, b)
        assertTrue(Settings.validTopic(Settings.newCmdTopic()))
    }
}
