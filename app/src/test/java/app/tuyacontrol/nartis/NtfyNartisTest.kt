package app.tuyacontrol.nartis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NtfyNartisTest {

    @Test
    fun parsesReadingMessage() {
        val body = """
            {"id":"a","time":1765287000,"event":"message","topic":"nartis-x","title":"Счётчик: 12 345,67 кВт·ч","message":"Т1 8 000,00 · Т2 3 000,00 · Т3 1 345,67\nСейчас: 1,20 кВт\n08.12, 14:30"}
        """.trimIndent()
        val list = NtfyNartis.parse(body)
        assertEquals(1, list.size)
        val s = list[0]
        assertEquals(1765287000000L, s.time)
        assertEquals(12345.67, s.total!!, 0.001)
        assertEquals(8000.0, s.t1!!, 0.001)
        assertEquals(3000.0, s.t2!!, 0.001)
        assertEquals(1345.67, s.t3!!, 0.001)
    }

    @Test
    fun handlesNonBreakingSpacesAndDash() {
        val body = """
            {"event":"message","time":1765287000,"title":"Счётчик: 12\u00A0345,67 кВт·ч","message":"Т1 — · Т2 — · Т3 —"}
        """.trimIndent()
        val s = NtfyNartis.parse(body).single()
        assertEquals(12345.67, s.total!!, 0.001)
        assertNull(s.t1)
        assertNull(s.t2)
        assertNull(s.t3)
    }

    @Test
    fun ignoresDailySummaryAndStatus() {
        val body = """
            {"event":"message","time":1765287000,"title":"Итог за 08.12","message":"Расход: 12,00 кВт·ч"}
            {"event":"message","time":1765288000,"title":"Счётчик НАРТИС","message":"нет данных"}
            {"event":"open","time":1765289000}
        """.trimIndent()
        assertTrue(NtfyNartis.parse(body).isEmpty())
    }

    @Test
    fun sortsByTimeAndDropsDuplicates() {
        val body = """
            {"event":"message","time":1765290000,"title":"Счётчик: 100,00 кВт·ч","message":"Т1 60,00 · Т2 30,00 · Т3 10,00"}
            {"event":"message","time":1765287000,"title":"Счётчик: 99,00 кВт·ч","message":"Т1 59,00 · Т2 30,00 · Т3 10,00"}
            {"event":"message","time":1765290000,"title":"Счётчик: 100,50 кВт·ч","message":"Т1 60,50 · Т2 30,00 · Т3 10,00"}
        """.trimIndent()
        val list = NtfyNartis.parse(body)
        assertEquals(2, list.size)
        assertEquals(1765287000000L, list[0].time)
        assertEquals(1765290000000L, list[1].time)
        // Более позднее сообщение с тем же временем заменяет предыдущее
        assertEquals(100.5, list[1].total!!, 0.001)
    }

    @Test
    fun parsesManualReadingWithExtraLine() {
        val body = """
            {"event":"message","time":1765287000,"title":"Счётчик: 5,00 кВт·ч","message":"По запросу\nТ1 5,00 · Т2 — · Т3 —\n08.12, 14:30"}
        """.trimIndent()
        val s = NtfyNartis.parse(body).single()
        assertEquals(5.0, s.total!!, 0.001)
        assertEquals(5.0, s.t1!!, 0.001)
        assertNull(s.t2)
    }
}
