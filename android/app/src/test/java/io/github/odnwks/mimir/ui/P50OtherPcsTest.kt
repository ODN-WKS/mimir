package io.github.odnwks.mimir.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.OtherPc
import io.github.odnwks.mimir.data.PcStats
import io.github.odnwks.mimir.data.StationState
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P50: the other PCs sit under This PC, on the status screen and on Your PC (owner, 2026-11-29). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
// Real text measuring, so a line too long for its room shows.
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class P50OtherPcsTest {
    @get:Rule val compose = createComposeRule()

    private val main = PcStats(38, 34359738368L, 68719476736L, 55)
    private val workshop = OtherPc("Workshop PC", PcStats(13, 8_589_934_592L, 34_359_738_368L, 3, threads = 24, cpuTempC = 41, gpuTempC = 38))
    private val attic = OtherPc("Attic PC", null)
    private val cpuLine = "41 °C · 3/24 threads · 13%"
    private val gpuLine = "38 °C · 3%"

    private fun state(others: List<OtherPc> = listOf(workshop, attic), online: Boolean = true): StationState {
        val s = ExampleData.awake()
        return s.copy(paired = true, pc = s.pc.copy(online = online), pcStats = main, otherPcs = others, pcSessions = emptyList())
    }

    private fun show(state: StationState, sessions: Boolean, fontScale: Float = 1f) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                MimirTheme(reduceMotion = true) {
                    if (sessions) PcSessionsScreen(state, FakeStation(state), Navigator()) else StatusScreen(state, FakeStation(state), Navigator())
                }
            }
        }
        compose.waitForIdle()
    }

    private fun top(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getBoundsInRoot().top

    private fun bothAreShownUnderThisPc() {
        for (t in listOf("THIS PC", "WORKSHOP PC", cpuLine, "8 of 32 GB", gpuLine, "ATTIC PC", "Not reachable")) {
            compose.onNodeWithText(t, useUnmergedTree = true).assertIsDisplayed()
        }
        assertTrue(top("THIS PC") < top("WORKSHOP PC"))
        assertTrue(top("WORKSHOP PC") < top(cpuLine))
        assertTrue(top(cpuLine) < top("ATTIC PC"))
        assertTrue(top("ATTIC PC") < top("Not reachable"))
        // The main PC's rows and the online one's; the unreachable one has none.
        for (label in listOf("Processor", "PC memory (RAM)", "Graphics")) compose.onAllNodesWithText(label, useUnmergedTree = true).assertCountEquals(2)
        compose.onNodeWithContentDescription("Processor, $cpuLine").assertExists()
        compose.onNodeWithContentDescription("PC memory (RAM), 8 of 32 GB").assertExists()
        compose.onNodeWithContentDescription("Graphics, $gpuLine").assertExists()
        compose.onNodeWithContentDescription("Attic PC, Not reachable").assertExists()
    }

    @Test fun onTheStatusScreen() {
        show(state(), sessions = false)
        bothAreShownUnderThisPc()
    }

    @Test fun onYourPc() {
        show(state(), sessions = true)
        bothAreShownUnderThisPc()
    }

    private fun onlyTheMainPc() {
        compose.onNodeWithText("THIS PC").assertIsDisplayed()
        compose.onAllNodesWithText("Processor", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("WORKSHOP PC").assertDoesNotExist()
        compose.onNodeWithText("Not reachable").assertDoesNotExist()
    }

    @Test fun noOtherPcsOnTheStatusScreen() {
        show(state(emptyList()), sessions = false)
        onlyTheMainPc()
    }

    @Test fun noOtherPcsOnYourPc() {
        show(state(emptyList()), sessions = true)
        onlyTheMainPc()
    }

    private fun noOtherCard() {
        compose.onNodeWithText("WORKSHOP PC").assertDoesNotExist()
        compose.onNodeWithText("ATTIC PC").assertDoesNotExist()
        compose.onNodeWithText("Not reachable").assertDoesNotExist()
    }

    @Test fun mainPcAwayShowsNoOtherPcOnTheStatusScreen() {
        show(state(online = false), sessions = false)
        noOtherCard()
    }

    @Test fun mainPcAwayShowsNoOtherPcOnYourPc() {
        show(state(online = false), sessions = true)
        noOtherCard()
    }

    @Test fun withEightPcsTheListUnderYourPcStaysInReachAndTheLastCardScrollsIntoView() {
        show(state((1..8).map { OtherPc("PC $it", workshop.stats) }), sessions = true)
        compose.onNodeWithText(PC_ALL_TAB).assertIsDisplayed()
        compose.onNodeWithText(PC_NOTHING_RUNNING).assertIsDisplayed()
        compose.onNodeWithText("PC 8").performScrollTo().assertIsDisplayed()
    }

    private val long = "Workshop PC beside the garden shed door "

    /** The name keeps to one line inside the screen; every other word is whole. */
    private fun nothingIsCut(sessions: Boolean) {
        val name = long.trim().padEnd(40, 's')
        assertEquals(40, name.length)
        show(state(listOf(OtherPc(name, workshop.stats), attic)), sessions, fontScale = 1.3f)
        fun layout(text: String, index: Int = 0): TextLayoutResult {
            val n = compose.onAllNodesWithText(text, useUnmergedTree = true)[index]
            val results = mutableListOf<TextLayoutResult>()
            n.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
            val box = n.getBoundsInRoot()
            assertTrue("past the edge: $text", box.left >= 0.dp && box.right <= 320.dp)
            return results.single()
        }
        assertEquals(1, layout(name.uppercase()).lineCount)
        for (t in listOf(cpuLine, gpuLine, "8 of 32 GB", "ATTIC PC", "Not reachable", "Processor", "Graphics")) {
            val r = layout(t)
            for (i in 0 until r.lineCount) {
                val w = r.getLineRight(i) - r.getLineLeft(i)
                assertTrue("line $i of \"$t\" is wider than its room: $w > ${r.size.width}", w <= r.size.width + 0.5f)
                assertTrue("\"$t\" is cut with dots", !r.isLineEllipsized(i))
            }
            for (i in 0 until r.lineCount - 1) {
                val end = r.getLineEnd(i)
                assertTrue("word cut in \"$t\" at $end", t[end - 1] == ' ' || t[end] == ' ')
            }
        }
    }

    @Test @Config(qualifiers = "w320dp-h844dp-xhdpi")
    fun longNameAndLargeTextOnTheStatusScreen() = nothingIsCut(sessions = false)

    @Test @Config(qualifiers = "w320dp-h844dp-xhdpi")
    fun longNameAndLargeTextOnYourPc() = nothingIsCut(sessions = true)
}
