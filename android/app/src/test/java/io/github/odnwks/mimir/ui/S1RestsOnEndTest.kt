package io.github.odnwks.mimir.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.Task
import io.github.odnwks.mimir.data.TaskMessage
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * S1 (owner, 2026-11-28: "the automatic convo follow doesn't quite follow the bottom, the three undulating dots
 * are become barely visible" and "the conversation view should sit on the floor completely, unless I swipe to
 * view something"): a task's conversation rests on its end, whatever is added there, until the person swipes up.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class S1RestsOnEndTest {
    @get:Rule val compose = createComposeRule()
    private val now = System.currentTimeMillis()

    /** Far longer than the screen: 40 messages, the last one the AI's. */
    private fun long(status: String = "Done", busy: Boolean = false, extra: List<TaskMessage> = emptyList()) = Task(
        id = "t1", title = "Long one", project = "Mímir", model = "Opus 5.5", age = "", steps = emptyList(),
        messages = (0 until 40).map { i -> TaskMessage("t1-$i", i % 2 == 1, "Message number $i of a long conversation", if (i % 2 == 1) "Play the reply" else "", atMs = now - (60 - i) * 60_000L) } + extra,
        question = null, permission = null, change = null, status = status, busy = busy, running = busy,
    )

    private fun show(t: Task, reduce: Boolean = true): (Task) -> Unit {
        val station = FakeStation(ExampleData.awake().copy(tasks = listOf(t)))
        var state by mutableStateOf(station.state.value)
        compose.setContent {
            CompositionLocalProvider(LocalReadAloud provides FakeReadAloud()) {
                MimirTheme(reduceMotion = reduce) { TaskScreen("t1", state, station, Navigator()) }
            }
        }
        compose.waitForIdle()
        return { next -> state = state.copy(tasks = listOf(next)); compose.waitForIdle() }
    }

    /** All of [n] is in view (what is scrolled out of sight is cut from its bounds), above the reply box. */
    private fun whole(n: SemanticsNode): Boolean {
        val box = compose.onNodeWithTag(COMPOSER_TAG).fetchSemanticsNode().boundsInRoot
        return n.boundsInRoot.height >= n.size.height - 0.5f && n.boundsInRoot.bottom <= box.top + 0.5f
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().firstOrNull()?.let { whole(it) } == true

    @Test fun onlyThePersonTakesTheViewOffItsEnd() {
        assertTrue("at the end: it rests there", restsOnEnd(rested = false, atEnd = true, byPerson = true))
        assertTrue("its own move stopped short, the end having moved on: still following", restsOnEnd(rested = true, atEnd = false, byPerson = false))
        assertFalse("swiped up to read", restsOnEnd(rested = true, atEnd = false, byPerson = true))
        assertFalse("reading above, and a move that isn't the person's: still reading", restsOnEnd(rested = false, atEnd = false, byPerson = false))
    }

    @Test fun aLongConversationOpensOnItsEnd() {
        show(long())
        assertTrue("the last message is whole in view as the task opens", shown("Message number 39 of a long conversation"))
    }

    @Test fun theThinkingDotsAreWholeInViewWhenTheyAppear() {
        val update = show(long())
        val mine = TaskMessage("t1-40", false, "and one more thing", atMs = now)
        update(long(extra = listOf(mine)))
        assertTrue("the person's own message is in view", shown("and one more thing"))
        // The task starts working: the dots are added under the message, with no new message.
        update(long(status = "Working", busy = true, extra = listOf(mine)))
        val dots = compose.onNodeWithTag(THINKING_TAG).fetchSemanticsNode()
        assertTrue("the three dots are whole in view (${dots.boundsInRoot} of ${dots.size})", whole(dots))
    }

    @Test fun theAnswerIsFollowedToItsLastLineAsItGrows() {
        val update = show(long(status = "Working", busy = true))
        var text = "The answer begins."
        repeat(6) {
            text += "\n\nAnother paragraph of the answer, long enough to take a few lines on a phone's screen, number $it."
            update(long(status = "Working", busy = true, extra = listOf(TaskMessage("t1-live", true, text, atMs = now))))
        }
        assertTrue("its last paragraph is whole in view", compose.onAllNodesWithText("number 5.", substring = true).fetchSemanticsNodes().isNotEmpty())
        val answer = compose.onAllNodesWithText("number 5.", substring = true).fetchSemanticsNodes().first()
        val box = compose.onNodeWithTag(COMPOSER_TAG).fetchSemanticsNode().boundsInRoot
        // Its end sits just above the reply box: nothing of it is under the box.
        assertEquals("the answer's end is in view", answer.boundsInRoot.bottom, answer.positionInRoot.y + answer.size.height, 0.5f)
        assertTrue(answer.boundsInRoot.bottom <= box.top + 0.5f)
    }

    @Test fun swipedUpToReadItStaysThereAndNewLinesWaitBehindTheChip() {
        val update = show(long())
        compose.onNodeWithText("Message number 39 of a long conversation").performTouchInput { swipeDown(startY = centerY, endY = centerY + 1500f) }
        compose.waitForIdle()
        assertFalse("the end is out of sight after the swipe", shown("Message number 39 of a long conversation"))
        update(long(extra = listOf(TaskMessage("t1-40", true, "Something new from the AI", "Play the reply", atMs = now))))
        assertFalse("the view stays where the person is reading", shown("Something new from the AI"))
        compose.onNodeWithText("New lines ↓").assertExists()
    }
}
