package io.github.odnwks.mimir.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.IncognitoTask
import io.github.odnwks.mimir.data.TaskMessage
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.nav.Sheet
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The reliability pieces a person notices (2026-11-27): a waiting task keeps its box; a PC Whisper stays a chat. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h740dp-xhdpi")
class QReliableTest {
    @get:Rule val compose = createComposeRule()
    private val nav = Navigator()

    /**
     * Owner, 2026-11-27 09:14: "it forces me to cancel to interact with the job and you". A task still waiting
     * for the PC shows that, with Cancel, and the reply box under it, so the person can always type and send.
     */
    @Test fun aTaskWaitingForThePcKeepsItsReplyBox() {
        val id = ExampleData.TASK_ALLOW
        val st = FakeStation().also { f ->
            f.set { s -> s.copy(tasks = s.tasks.map { if (it.id == id) it.copy(waitingToStart = true, canCancel = true, permission = null, question = null) else it }) }
        }
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); nav.open(Screen.Task(id)); compose.waitForIdle()
        compose.onNodeWithText("Cancel this task").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reply to this task").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reply to this task").performTextInput("and the pots too")
        compose.onNodeWithText("and the pots too").assertIsDisplayed()
    }

    private val talk = listOf(
        TaskMessage("w1-0", false, "How long do I boil an egg?"),
        TaskMessage("w1-1", true, "About 9 minutes for a firm yolk."),
        TaskMessage("w1-2", false, "And a soft one?"),
        TaskMessage("w1-3", true, "About 6 minutes."),
    )

    private fun whisper(messages: List<TaskMessage> = talk, working: Boolean = false) = FakeStation(
        ExampleData.awake().copy(incognito = IncognitoTask("How long do I boil", "Recipe box", "Qwen 3.6", talk.first().text, talk.last().text, "Play the reply", id = "w1", messages = messages, working = working)),
    )

    /** R11: a Whisper's everyday question stays a chat: every message shows, in the chat's look, with the chat's box. */
    @Test fun aWhisperOnThePcIsAChatWithEveryMessage() {
        val st = whisper()
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); nav.open(Screen.IncognitoTask); compose.waitForIdle()
        talk.forEach { compose.onNodeWithText(it.text, substring = true).assertExists() }
        // The chat's own Whisper box and bar, not a task's.
        compose.onNodeWithContentDescription("Whisper to $AI_NAME").assertExists()
        compose.onNodeWithText("Reply to this Whisper task").assertDoesNotExist()
        compose.onNodeWithText("When you're done").assertDoesNotExist()
        compose.onNodeWithText(whisperOnPcLine("Qwen 3.6")).assertIsDisplayed()
        compose.onNodeWithContentDescription(END_WHISPER_BUTTON).performClick(); compose.waitForIdle()
        assertEquals(Sheet.EndIncognito, nav.sheet)
    }

    /** While the PC writes, the three dots show under the person's message, as in a chat. */
    @Test fun aWhisperShowsThinkingWhileThePcWrites() {
        val st = whisper(talk.take(3), working = true)
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); nav.open(Screen.IncognitoTask); compose.waitForIdle()
        compose.onNodeWithText("And a soft one?").assertExists()
        compose.onNodeWithTag(THINKING_TAG).assertExists()
    }

    @Test fun theLineUnderTheBarSaysWhereAndThatNothingIsKept() {
        assertEquals("Qwen 3.6, on your PC · nothing is kept", whisperOnPcLine("Qwen 3.6"))
        assertEquals("On your PC · nothing is kept", whisperOnPcLine(""))
    }
}
