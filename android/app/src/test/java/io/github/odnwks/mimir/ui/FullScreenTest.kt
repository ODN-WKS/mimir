package io.github.odnwks.mimir.ui

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.odnwks.mimir.MainActivity
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Full screen (owner, 2026-11-28): one switch hides Android's top bar and buttons, and Mímir's top row
 * sits at the very top, around the camera hole.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w384dp-h832dp-xxhdpi")
class FullScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val tmp = org.junit.rules.TemporaryFolder()
    private val nav = Navigator()
    private val id = ExampleData.TASK_ALLOW
    private val prefs get() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(PHONE_CHAT_PREFS, 0)

    @After fun off() { prefs.edit().clear().commit() }

    /** A punch hole in the middle of the top edge, 30 dp wide and 32 dp high. */
    private fun hole(): Rect {
        val d = 3
        return Rect((192 - 15) * d, 0, (192 + 15) * d, 32 * d)
    }

    private fun start(on: Boolean, holes: List<Rect> = emptyList(), open: Screen? = null) {
        prefs.edit().putBoolean(FULL_SCREEN, on).commit()
        val station = FakeStation().also { s ->
            s.set { x -> x.copy(incognito = null, tasks = x.tasks.map { if (it.id == id) it.copy(permission = null, question = null, stopped = false, busy = true, status = "Working", sign = io.github.odnwks.mimir.data.LiveSign(doing = "Thinking", turnUnix = System.currentTimeMillis() / 1000 - 72)) else it }) }
        }
        val engine = testEngine(tmp.newFolder(), ready = true)
        compose.setContent {
            CompositionLocalProvider(LocalCameraHole provides holes, LocalPhoneEngine provides engine) { MimirTheme(reduceMotion = true) { AppRoot(station, nav) } }
        }
        compose.waitForIdle()
        if (open != null) { compose.runOnUiThread { nav.open(open) }; compose.waitForIdle() }
    }

    private fun bounds(description: String) = compose.onNodeWithContentDescription(description).fetchSemanticsNode().boundsInRoot

    private fun clearOfHole(description: String) {
        val b = bounds(description)
        val h = hole()
        assertTrue("$description $b is under the camera $h", b.right <= h.left || b.left >= h.right || b.top >= h.bottom)
    }

    private fun words(text: String) = compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes()

    @Test fun theSwitchIsOnLookAndSizeOffAtFirstAndKept() {
        compose.setContent { MimirTheme { GeneralScreen(FakeStation().state.value, nav) } }
        val toggle = compose.onNode(isToggleable() and hasText("Full screen"))
        toggle.performScrollTo().assertIsOff()
        toggle.performClick()
        compose.waitForIdle()
        toggle.assertIsOn()
        assertTrue(prefs.getBoolean(FULL_SCREEN, false))
        assertTrue("a new activity reads it", fullScreenOn(Robolectric.buildActivity(ComponentActivity::class.java).setup().get()))
    }

    private class Bars : SystemBars {
        val done = mutableListOf<String>()
        override fun showOnlyOnSwipe() { done += "swipe" }
        override fun hideTop() { done += "hideTop" }
        override fun showBottom() { done += "showBottom" }
        override fun show() { done += "show" }
    }

    @Test fun onHidesTheBarsAndOffShowsThem() {
        assertEquals(listOf("swipe", "showBottom", "hideTop"), Bars().also { applyFullScreen(true, it) }.done)
        assertEquals(listOf("show"), Bars().also { applyFullScreen(false, it) }.done)
    }

    private fun mainActivity(): org.robolectric.android.controller.ActivityController<MainActivity> {
        val intent = Intent(ApplicationProvider.getApplicationContext<Context>(), MainActivity::class.java).putExtra("check", true).putExtra("example", true)
        runCatching { androidx.work.WorkManager.initialize(ApplicationProvider.getApplicationContext(), androidx.work.Configuration.Builder().build()) }
        return Robolectric.buildActivity(MainActivity::class.java, intent).setup()
    }

    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun barsShown(a: android.app.Activity): Boolean {
        idle()
        return ViewCompat.getRootWindowInsets(a.window.decorView)!!.isVisible(WindowInsetsCompat.Type.statusBars())
    }

    private fun bottomShown(a: android.app.Activity): Boolean {
        idle()
        return ViewCompat.getRootWindowInsets(a.window.decorView)!!.isVisible(WindowInsetsCompat.Type.navigationBars())
    }

    @Test fun onTheRealWindowTheSwitchHidesTheBarsAndOffShowsThem() {
        val started = mainActivity()
        val a = started.get()
        assertTrue("bars at first", barsShown(a))
        prefs.edit().putBoolean(FULL_SCREEN, true).commit()
        a.applyFullScreen()
        assertTrue("hidden with the switch on", !barsShown(a))
        assertTrue("the bottom bar stays, so a back swipe does not bring the top bar down", bottomShown(a))
        prefs.edit().putBoolean(FULL_SCREEN, false).commit()
        a.applyFullScreen()
        assertTrue("shown again with the switch off", barsShown(a))
        started.pause().stop().destroy()
    }

    @Test fun offGettingTheFocusBackLeavesTheBarsAlone() {
        val started = mainActivity()
        val a = started.get()
        // Hidden by something else: with the switch off Mímir has no say.
        WindowCompat.getInsetsController(a.window, a.window.decorView).hide(WindowInsetsCompat.Type.statusBars())
        assertTrue("hidden", !barsShown(a))
        a.onWindowFocusChanged(true)
        assertTrue("Mímir showed the bars on focus with the switch off", !barsShown(a))
        started.pause().stop().destroy()
    }

    private fun layoutOf(text: String): androidx.compose.ui.text.TextLayoutResult {
        val laid = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().first()
            .config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(laid)
        return laid.single()
    }

    @Test fun offTheWhisperNameWrapsAsBefore() {
        compose.setContent { MimirTheme { WhisperTopBar(onEnd = {}) } }
        assertEquals(Int.MAX_VALUE, layoutOf(WHISPER_NAME).layoutInput.maxLines)
    }

    @Test fun withNoRoomWordsStopAtHalfSizeAndEndInDots() {
        val style = androidx.compose.ui.text.TextStyle(fontSize = 20.sp, lineHeight = 24.sp)
        compose.setContent { Box(Modifier.width(0.dp)) { FitWords("Look and size", style, Color.White) } }
        val input = layoutOf("Look and size").layoutInput
        assertTrue("${input.style.fontSize}", input.style.fontSize.value >= 10f)
        assertEquals(TextOverflow.Ellipsis, input.overflow)
    }

    /** A tablet with the menu always open and two panes: a corner's side room is only for what is in that corner. */
    @Test @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun onATabletACornerHoleMovesOnlyWhatIsInThatCorner() {
        val d = 2
        val holes = androidx.compose.runtime.mutableStateOf(emptyList<Rect>())
        prefs.edit().putBoolean(FULL_SCREEN, true).commit()
        val station = FakeStation()
        val engine = testEngine(tmp.newFolder(), ready = true)
        compose.setContent {
            CompositionLocalProvider(LocalCameraHole provides holes.value, LocalPhoneEngine provides engine) { MimirTheme(reduceMotion = true) { AppRoot(station, nav) } }
        }
        compose.runOnUiThread { nav.open(Screen.Task(id)) }
        compose.waitForIdle()
        fun row() = compose.onNodeWithTag(TASK_TOP_ROW).fetchSemanticsNode().boundsInRoot
        fun pillLeft() = compose.onNodeWithTag(TASK_TOP_ROW).onChildren().onFirst().fetchSemanticsNode().boundsInRoot.left
        fun menuTop() = compose.onAllNodesWithText(MENU_SEARCH, useUnmergedTree = true).fetchSemanticsNodes().first().boundsInRoot.top
        assertTrue("the task is in the right pane: ${row()}", row().left > 300 * d)
        val pill = pillLeft()
        val menu = menuTop()
        holes.value = listOf(Rect(1240 * d, 0, 1270 * d, 32 * d))
        compose.waitForIdle()
        assertEquals("a right corner hole moved the menu", menu, menuTop(), 1f)
        holes.value = listOf(Rect(10 * d, 0, 40 * d, 32 * d))
        compose.waitForIdle()
        assertEquals("a left corner hole moved the right pane's row", pill, pillLeft(), 1f)
        assertTrue("the menu is under a left corner hole", menuTop() > menu)
    }

    @Test fun theHomeRowIsAtTheVeryTopAroundTheCamera() {
        start(on = true, holes = listOf(hole()))
        listOf(MENU_BUTTON, "Change who answers", "New chat").forEach { name ->
            val node = compose.onAllNodesWithContentDescription(name, substring = true).fetchSemanticsNodes().first()
            val b = node.boundsInRoot
            val h = hole()
            assertTrue("$name is at the very top: $b", b.top < 12 * 3)
            assertTrue("$name $b is under the camera", b.right <= h.left || b.left >= h.right)
        }
    }

    @Test fun withNoHoleTheHomeRowIsAtTheVeryTop() {
        start(on = true)
        assertTrue(bounds("New chat").top < 6 * 3)
    }

    @Test fun offTheRowsAreWhereTheyWere() {
        start(on = false, holes = listOf(hole()), open = Screen.General)
        // The back arrow keeps its 12 dp of space above.
        assertTrue("${bounds("Back")}", bounds("Back").top >= 12 * 3 - 1)
    }

    @Test fun aPagesBackArrowAndTitleGoAroundTheCamera() {
        start(on = true, holes = listOf(hole()), open = Screen.General)
        val back = bounds("Back")
        assertTrue("$back", back.top < 6 * 3)
        clearOfHole("Back")
        val title = words("Look and size").first().boundsInRoot
        assertTrue("title $title", title.right <= hole().left || title.top >= hole().bottom)
    }

    /** At the S25's own setting the room beside the camera is narrow: words get smaller, never broken. */
    @Test @Config(qualifiers = "w339dp-h733dp-xxhdpi")
    fun besideTheCameraNoWordIsBrokenAtTheNarrowestSize() {
        val d = 3
        start(on = true, holes = listOf(Rect((169 - 21) * d, 0, (169 + 21) * d, 40 * d)), open = Screen.General)
        listOf(Screen.General, Screen.NeedsYou, Screen.Settings).forEach { page ->
            compose.runOnUiThread { nav.open(page) }
            compose.waitForIdle()
            val title = when (page) { Screen.General -> "Look and size"; Screen.NeedsYou -> "Needs you"; else -> "Settings" }
            val node = compose.onAllNodesWithText(title, useUnmergedTree = true).fetchSemanticsNodes().first { it.boundsInRoot.top < 80 * d && it.boundsInRoot.width > 0 }
            val laid = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(laid)
            val r = laid.single()
            for (line in 0 until r.lineCount - 1) assertEquals("$title is broken mid-word", ' ', title[r.getLineEnd(line) - 1])
        }
    }

    private fun taskRow() {
        assertEquals(0, words("Thinking").size)
        assertEquals(0, words("min").filter { it.boundsInRoot.top < 60 * 3 }.size)
        assertTrue("the state pill", words("Working").any { it.boundsInRoot.top < 80 * 3 })
        compose.onNodeWithContentDescription("Stop").assertExists()
        compose.onNodeWithContentDescription(TASK_OPTIONS).assertExists()
    }

    @Test fun withNoHoleATasksRowIsAtTheVeryTopWithNoStatusWords() {
        start(on = true, open = Screen.Task(id))
        taskRow()
        assertTrue("${bounds(TASK_OPTIONS)}", bounds(TASK_OPTIONS).top < 6 * 3)
    }

    @Test fun withAHoleATasksRowHasNothingUnderTheCamera() {
        start(on = true, holes = listOf(hole()), open = Screen.Task(id))
        taskRow()
        clearOfHole("Stop")
        clearOfHole(TASK_OPTIONS)
        words("Working").filter { it.boundsInRoot.top < 80 * 3 }.forEach { assertTrue("${it.boundsInRoot}", it.boundsInRoot.right <= hole().left || it.boundsInRoot.top >= hole().bottom) }
    }

    @Test fun withAHoleATasksRowIsAtTheVeryTop() = rowBesideTheHole(hole())

    @Test fun withADeepHoleATasksRowIsAtTheVeryTop() = rowBesideTheHole(Rect(171 * 3, 0, 213 * 3, 44 * 3))

    private fun rowBesideTheHole(h: Rect) {
        start(on = true, holes = listOf(h), open = Screen.Task(id))
        val row = compose.onNodeWithTag(TASK_TOP_ROW).fetchSemanticsNode().boundsInRoot
        assertTrue("the row's top edge: $row", row.top < 1f)
        val pill = words("Working").first { it.boundsInRoot.top < 80 * 3 }.boundsInRoot
        listOf("pill" to pill, "Stop" to bounds("Stop"), "dots" to bounds(TASK_OPTIONS)).forEach { (name, b) ->
            assertTrue("$name $b is under the camera", b.right <= h.left || b.left >= h.right)
            assertTrue("$name $b is below the camera, not beside it", b.top < h.bottom && b.bottom <= maxOf(h.bottom + 4 * 3, 48 * 3))
        }
    }

    @Test fun offATaskStillSaysWhatItIsDoing() {
        start(on = false, open = Screen.Task(id))
        assertTrue(words("Thinking").isNotEmpty())
    }

    @Test fun holesAreSortedIntoMiddleAndCorners() {
        val s = topStrip(listOf(Rect(500, 0, 580, 90)), 1080, 0f, 10f, 144f, 24f)
        assertEquals(Rect(490, 0, 590, 100), s.hole)
        val corner = topStrip(listOf(Rect(40, 0, 120, 90)), 1080, 0f, 10f, 144f, 24f)
        assertEquals(null, corner.hole)
        assertEquals(130f, corner.start, 0f)
        assertEquals(0f, corner.end, 0f)
        assertEquals("Phone", shortAnswerer("This phone"))
    }
}
