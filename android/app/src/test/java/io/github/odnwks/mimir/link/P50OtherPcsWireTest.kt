package io.github.odnwks.mimir.link

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** P50: the truth's `other_pcs`, read strictly. */
@RunWith(RobolectricTestRunner::class)
class P50OtherPcsWireTest {
    private val example = """[{"name":"Workshop PC","online":true,"stats":{"cpu":12.5,"mem_used":8000000000,"mem_total":32000000000,"gpu":3.0,"threads":24,"cpu_temp_c":41,"gpu_temp_c":38}},{"name":"Attic PC","online":false}]"""

    private fun truth(otherPcs: Any?): LTruth {
        val o = JSONObject("""{"run_id":"r1","rev":1,"as_of":5}""")
        if (otherPcs != null) o.put("other_pcs", otherPcs)
        return Wire.truth(o)
    }

    private val stats = """{"cpu":1,"mem_used":1,"mem_total":2}"""

    @Test fun theExampleGivesTwoPcs() {
        val l = truth(JSONArray(example)).otherPcs
        assertEquals(listOf("Workshop PC", "Attic PC"), l.map { it.name })
        val s = l[0].stats!!
        assertEquals(13L, Math.round(s.cpu))
        assertEquals(24, s.threads)
        assertEquals(41, s.cpuTempC)
        assertEquals(38, s.gpuTempC)
        assertEquals(32_000_000_000L, s.memTotal)
        assertNull(l[1].stats)
    }

    @Test fun noKeyGivesNone() = assertTrue(truth(null).otherPcs.isEmpty())

    @Test fun atMostEight() {
        val a = JSONArray()
        repeat(9) { a.put(JSONObject().put("name", "PC $it").put("online", false)) }
        assertEquals((0..7).map { "PC $it" }, truth(a).otherPcs.map { it.name })
    }

    @Test fun aLongNameIsTrimmedAndCut() {
        val a = JSONArray().put(JSONObject().put("name", "  " + "a".repeat(60) + "  "))
        assertEquals("a".repeat(40), truth(a).otherPcs.single().name)
        val emoji = JSONArray().put(JSONObject().put("name", "a".repeat(39) + "😀"))
        assertEquals("a".repeat(39), truth(emoji).otherPcs.single().name)
    }

    @Test fun junkEntriesAreSkipped() {
        val a = JSONArray("""[{"online":false},{"name":"   "},{"name":7},{"name":null},"x",3,null,[],{"name":"Attic PC"}]""")
        assertEquals(listOf("Attic PC"), truth(a).otherPcs.map { it.name })
    }

    @Test fun onlineWithoutUsableStatsIsNotReachable() {
        val a = JSONArray(
            """[{"name":"A","online":true},{"name":"B","online":true,"stats":"x"},{"name":"C","online":true,"stats":{"cpu":1}},
            {"name":"D","online":true,"stats":{"mem_total":0}},{"name":"E","online":false,"stats":$stats},{"name":"F","online":"junk","stats":$stats}]""",
        )
        val l = truth(a).otherPcs
        assertEquals(6, l.size)
        assertTrue(l.all { it.stats == null })
    }

    @Test fun aStringOrANumberInsteadOfAListGivesNone() {
        assertTrue(truth("Workshop PC").otherPcs.isEmpty())
        assertTrue(truth(example).otherPcs.isEmpty())
        assertTrue(truth(7).otherPcs.isEmpty())
        assertTrue(truth(JSONObject()).otherPcs.isEmpty())
    }
}
