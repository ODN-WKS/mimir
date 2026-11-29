package io.github.odnwks.mimir.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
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
import io.github.odnwks.mimir.ui.theme.Palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P55: the other PCs' headings look like THIS PC's, and "Your PC" shows when more cards are below. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class P55PcsLookTest {
    @get:Rule val compose = createComposeRule()

    private val main = PcStats(38, 34359738368L, 68719476736L, 55)
    private val workshop = OtherPc("Workshop PC", PcStats(13, 8_589_934_592L, 34_359_738_368L, 3, threads = 24, cpuTempC = 41, gpuTempC = 38))
    private val attic = OtherPc("Attic PC", null)
    private val eight = (1..8).map { OtherPc("Spare PC $it", workshop.stats) }
    private val sign = "more-pcs-below"

    private fun state(others: List<OtherPc>): StationState {
        val s = ExampleData.awake()
        return s.copy(paired = true, pc = s.pc.copy(online = true), pcStats = main, otherPcs = others, pcSessions = emptyList())
    }

    private fun show(others: List<OtherPc>, sessions: Boolean = true, fontScale: Float = 1f) {
        val state = state(others)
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

    private fun node(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node(text).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single()
    }

    private fun spoken(text: String) = node(text).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)

    private fun headingsLookLikeThisPc(sessions: Boolean) {
        show(listOf(workshop, attic), sessions)
        val first = layout("THIS PC").layoutInput.style
        assertEquals(Palette.TextDim, first.color)
        for (t in listOf("WORKSHOP PC", "ATTIC PC")) {
            node(t).assertIsDisplayed()
            assertEquals(t, first, layout(t).layoutInput.style)
        }
        node("Workshop PC").assertDoesNotExist()
        node("Attic PC").assertDoesNotExist()
    }

    @Test fun headingsOnTheStatusScreen() = headingsLookLikeThisPc(sessions = false)

    @Test fun headingsOnYourPc() = headingsLookLikeThisPc(sessions = true)

    private fun spokenWordsKeepThePlainName(sessions: Boolean) {
        show(listOf(workshop, attic), sessions)
        compose.onNodeWithContentDescription("Attic PC, Not reachable").assertExists()
        assertEquals(listOf("Attic PC"), spoken("ATTIC PC"))
        assertEquals(listOf("Workshop PC"), spoken("WORKSHOP PC"))
    }

    @Test fun spokenWordsOnTheStatusScreen() = spokenWordsKeepThePlainName(sessions = false)

    @Test fun spokenWordsOnYourPc() = spokenWordsKeepThePlainName(sessions = true)

    private fun scrollCardsToTheEnd() {
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("THIS PC")), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.waitForIdle()
    }

    @Test fun theSignIsThereWithEightPcsAndGoneAtTheEnd() {
        show(eight)
        compose.onNodeWithTag(sign).assertIsDisplayed()
        // Nothing for a screen reader on it.
        val config = compose.onNodeWithTag(sign, useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(config.config.getOrNull(SemanticsProperties.ContentDescription) == null && config.children.isEmpty())
        scrollCardsToTheEnd()
        compose.onNodeWithTag(sign).assertDoesNotExist()
        node("SPARE PC 8").assertIsDisplayed()
    }

    @Test fun aSwipeThatStartsOnTheSignScrollsTheCards() {
        show(eight)
        val before = node("THIS PC").fetchSemanticsNode().positionInRoot.y
        compose.onNodeWithTag(sign).performTouchInput { swipe(center, center.copy(y = center.y - 200.dp.toPx()), 300) }
        compose.waitForIdle()
        assertTrue(node("THIS PC").fetchSemanticsNode().positionInRoot.y < before)
    }

    @Test fun theSignTakesNoRoom() {
        show(eight)
        val shown = compose.onNodeWithTag(sign).getBoundsInRoot()
        val rowWithSign = node(PC_SETTINGS_ROW).getBoundsInRoot().top
        assertEquals(28f, (shown.bottom - shown.top).value, 0.5f)
        assertTrue(shown.bottom <= rowWithSign)
        scrollCardsToTheEnd()
        compose.onNodeWithTag(sign).assertDoesNotExist()
        assertEquals(rowWithSign, node(PC_SETTINGS_ROW).getBoundsInRoot().top)
    }

    @Test fun noSignWithNoOtherPc() {
        show(emptyList())
        compose.onNodeWithTag(sign).assertDoesNotExist()
    }

    @Test fun noSignWithOneOtherPcThatFits() {
        show(listOf(workshop))
        node("WORKSHOP PC").assertIsDisplayed()
        compose.onNodeWithTag(sign).assertDoesNotExist()
    }

    private fun aLongNameStaysOnOneLine(sessions: Boolean) {
        val name = "Workshop PC beside the garden shed door".padEnd(40, 's')
        assertEquals(40, name.length)
        show(listOf(OtherPc(name, workshop.stats), attic), sessions, fontScale = 1.3f)
        val shown = name.uppercase(java.util.Locale.ROOT)
        assertEquals(1, layout(shown).lineCount)
        val box = node(shown).getBoundsInRoot()
        assertTrue("past the edge", box.left >= 0.dp && box.right <= 320.dp)
        val r = layout(shown)
        assertTrue("wider than its room", r.getLineRight(0) - r.getLineLeft(0) <= r.size.width + 0.5f)
        assertEquals(listOf(name), spoken(shown))
    }

    @Test @Config(qualifiers = "w320dp-h844dp-xhdpi")
    fun longNameOnTheStatusScreen() = aLongNameStaysOnOneLine(sessions = false)

    @Test @Config(qualifiers = "w320dp-h844dp-xhdpi")
    fun longNameOnYourPc() = aLongNameStaysOnOneLine(sessions = true)
}
