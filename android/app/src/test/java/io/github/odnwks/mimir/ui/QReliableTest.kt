package io.github.odnwks.mimir.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import io.github.odnwks.mimir.data.LinkStation
import io.github.odnwks.mimir.data.ModelStore
import io.github.odnwks.mimir.data.ProjectStore
import io.github.odnwks.mimir.data.Station
import io.github.odnwks.mimir.data.StationState
import io.github.odnwks.mimir.link.LinkApi
import io.github.odnwks.mimir.link.Vault
import io.github.odnwks.mimir.standalone.Skill
import io.github.odnwks.mimir.standalone.TurnPicture
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.rules.TemporaryFolder
import java.io.File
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

    // Round 2: the moment a waiting task is accepted (its id changes from this phone's own to the PC's).

    private val phoneId = "t-1"
    private val realId = "real-1"
    private val seed = ExampleData.awake().tasks.first { it.id == ExampleData.TASK_ALLOW }.copy(
        permission = null, question = null, change = null, messages = listOf(TaskMessage("m0", false, "Water the beds")),
    )

    private class Spy(val fake: FakeStation) : Station by fake {
        val replies = mutableListOf<Triple<String, String, List<TurnPicture>>>()
        val kept = mutableListOf<Pair<String?, Int>>()
        val listened = mutableListOf<Int>()
        override fun canAttachToTasks() = true
        override fun replyAsync(taskId: String, text: String, pictures: List<TurnPicture>, files: List<io.github.odnwks.mimir.standalone.TurnFile>, typed: Boolean, done: (Boolean) -> Unit) {
            replies += Triple(taskId, text, pictures); done(true)
        }
        override fun keepRecording(taskId: String?, wav: ByteArray, seconds: Int) { kept += taskId to wav.size }
        override fun listen(wav: ByteArray, done: (String?, String?) -> Unit) { listened += wav.size; done("and the pots", null) }
    }

    private fun waitingStation(): Spy {
        val waiting = seed.copy(id = phoneId, waitingToStart = true, canCancel = true, busy = false)
        return Spy(FakeStation(ExampleData.awake().copy(tasks = listOf(waiting), needsYou = emptyList())))
    }

    private fun openWaiting(st: Station) {
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); nav.open(Screen.Task(phoneId)); compose.waitForIdle()
    }

    /** The PC accepts the task; with [late], its copy of the task has not arrived yet. */
    private fun accept(st: Spy, late: Boolean = false) {
        val real = seed.copy(id = realId)
        st.fake.set { it.copy(tasks = if (late) emptyList() else listOf(real), startedTasks = mapOf(phoneId to realId)) }
        compose.waitForIdle()
    }

    private fun send() { compose.onNodeWithContentDescription("Send").performClick(); compose.waitForIdle() }

    @Test fun picturesPickedOnAWaitingTaskStayWhenThePcAcceptsIt() {
        AttachStore.forget("task-$phoneId"); AttachStore.forget("task-$realId")
        val st = waitingStation(); openWaiting(st)
        val picture = TurnPicture("p1", "bed.jpg", ByteArray(3))
        compose.runOnIdle { AttachStore.of("task-$phoneId").second += picture } // what picking it does
        compose.onNodeWithContentDescription("Reply to this task").performTextInput("see this")
        compose.onNodeWithContentDescription("Picture: bed.jpg").assertExists()
        accept(st)
        compose.onNodeWithContentDescription("Picture: bed.jpg").assertExists()
        send()
        val (to, words, pictures) = st.replies.single()
        assertEquals(realId, st.state.value.task(to)?.id)
        assertEquals("see this", words)
        assertEquals(listOf(picture), pictures)
    }

    @Test fun aSkillPickedOnAWaitingTaskStaysWhenThePcAcceptsIt() {
        val st = waitingStation(); openWaiting(st)
        compose.runOnIdle { nav.skillBox = "task-$phoneId"; nav.skill = Skill.People } // what picking it does
        compose.onNodeWithContentDescription("Reply to this task").performTextInput("the roses")
        accept(st)
        compose.onNodeWithContentDescription("Skill: ${Skill.People.title}", substring = true).assertExists()
        send()
        assertEquals(Skill.withWords("the roses", Skill.People), st.replies.single().second)
    }

    private fun micOpen() = Thread.getAllStackTraces().keys.any { it.name == "recorder" && it.isAlive }

    private fun startRecording(st: Spy) {
        org.robolectric.Shadows.shadowOf(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        // A microphone that gives sound at about the speed of a real one, so the recording lasts.
        org.robolectric.shadows.ShadowAudioRecord.setSourceProvider {
            object : org.robolectric.shadows.ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                    Thread.sleep(sizeInShorts / 16L)
                    return sizeInShorts
                }
            }
        }
        openWaiting(st)
        compose.runOnIdle { nav.taskAsk = io.github.odnwks.mimir.nav.TASK_ASK_TALK }; compose.waitForIdle() // the three dots, "Talk"
        assertTrue("recording", micOpen())
        compose.onNodeWithContentDescription("Stop listening").assertExists()
        Thread.sleep(500)
    }

    @Test fun aRecordingRunningAsTheWaitingTaskStartsIsStoppedAndKept() {
        val st = waitingStation(); startRecording(st)
        accept(st)
        // Still the same recording on the same box: one tap stops it, and the words come into the box.
        compose.onNodeWithContentDescription("Stop listening").performClick(); compose.waitForIdle()
        assertTrue("the microphone is closed", !micOpen())
        assertEquals(1, st.listened.size + st.kept.size)
        compose.onNodeWithContentDescription("Reply to this task").assertTextContains("and the pots", substring = true)
    }

    @Test fun aRecordingIsKeptWhenTheTaskPageShowsGettingItFromThePc() {
        val st = waitingStation(); startRecording(st)
        accept(st, late = true)
        compose.onNodeWithText("Getting this task from your PC…").assertExists()
        assertTrue("the microphone is closed", !micOpen())
        assertEquals("nothing is sent or queued without a tap", 0, st.kept.size + st.replies.size)
        accept(st) // the PC's copy arrives: the recording is there for the real task, as words in its box
        compose.onNodeWithContentDescription("Reply to this task").assertTextContains("and the pots", substring = true)
        assertEquals(0, st.kept.size + st.replies.size)
    }

    private fun ordinaryStation() = Spy(FakeStation(ExampleData.awake().copy(tasks = listOf(seed.copy(id = phoneId)), needsYou = emptyList())))

    private fun leaveAndReopen(st: Spy, away: Boolean = false) {
        compose.runOnIdle { nav.back() }; compose.waitForIdle()
        assertTrue("the microphone is closed", !micOpen())
        assertEquals("nothing is sent or queued without a tap", 0, st.kept.size + st.replies.size)
        if (away) st.fake.set { it.copy(paired = true, pc = it.pc.copy(online = false)) }
        compose.runOnIdle { nav.open(Screen.Task(phoneId)) }; compose.waitForIdle()
        assertEquals(0, st.kept.size + st.replies.size)
    }

    @Test fun leavingATaskWhileRecordingSendsNothingAndOffersTheWords() {
        val st = ordinaryStation(); startRecording(st)
        leaveAndReopen(st)
        compose.onNodeWithContentDescription("Reply to this task").assertTextContains("and the pots", substring = true)
        send()
        assertEquals("and the pots", st.replies.single().second)
    }

    @Test fun aRecordingLeftWhileThePcIsAwayWaitsUnsentUntilItCanBeTurnedIntoWords() {
        val st = ordinaryStation(); startRecording(st)
        leaveAndReopen(st, away = true)
        compose.onNodeWithText(LEFT_RECORDING_WAITS).assertExists()
        assertEquals(0, st.listened.size)
        st.fake.set { it.copy(pc = it.pc.copy(online = true)) }; compose.waitForIdle()
        compose.onNodeWithContentDescription("Reply to this task").assertTextContains("and the pots", substring = true)
        compose.onNodeWithText(LEFT_RECORDING_WAITS).assertDoesNotExist()
        assertEquals(0, st.kept.size + st.replies.size)
    }

    @Test fun removingAWaitingRecordingDropsIt() {
        val st = ordinaryStation(); startRecording(st)
        leaveAndReopen(st, away = true)
        compose.onNodeWithText("Remove recording").performClick(); compose.waitForIdle()
        st.fake.set { it.copy(pc = it.pc.copy(online = true)) }; compose.waitForIdle()
        compose.onNodeWithText(LEFT_RECORDING_WAITS).assertDoesNotExist()
        assertEquals(0, st.listened.size + st.kept.size + st.replies.size)
    }

    @Test fun clearingTheBoxDropsAWaitingRecording() {
        val st = ordinaryStation(); startRecording(st)
        leaveAndReopen(st, away = true)
        compose.onNodeWithContentDescription("Reply to this task").performTextInput("no")
        compose.onNodeWithContentDescription("Reply to this task").performTextClearance()
        compose.waitForIdle()
        st.fake.set { it.copy(pc = it.pc.copy(online = true)) }; compose.waitForIdle()
        compose.onNodeWithText(LEFT_RECORDING_WAITS).assertDoesNotExist()
        assertEquals(0, st.listened.size + st.kept.size + st.replies.size)
    }

    @Test fun whatWasTypedOnAWaitingTaskIsThereWhenReopenedAfterThePcAcceptsIt() {
        AttachStore.forget("task-$phoneId"); AttachStore.forget("task-$realId")
        val st = waitingStation(); openWaiting(st)
        val picture = TurnPicture("p1", "bed.jpg", ByteArray(3))
        compose.runOnIdle {
            AttachStore.of("task-$phoneId").second += picture // what picking it does
            nav.skillBox = "task-$phoneId"; nav.skill = Skill.People // what picking it does
        }
        compose.onNodeWithContentDescription("Reply to this task").performTextInput("the roses")
        compose.runOnIdle { nav.back() }; compose.waitForIdle()
        accept(st)
        compose.runOnIdle { nav.open(Screen.Task(realId)) }; compose.waitForIdle()
        compose.onNodeWithContentDescription("Reply to this task").assertTextContains("the roses", substring = true)
        compose.onNodeWithContentDescription("Picture: bed.jpg").assertExists()
        compose.onNodeWithContentDescription("Skill: ${Skill.People.title}", substring = true).assertExists()
        send()
        val (to, words, pictures) = st.replies.single()
        assertEquals(realId, to)
        assertEquals(Skill.withWords("the roses", Skill.People), words)
        assertEquals(listOf(picture), pictures)
    }

    private fun openWhisper() { nav.open(Screen.IncognitoTask); compose.waitForIdle() }

    private fun typeThenVisitSettings(st: FakeStation) {
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); openWhisper()
        compose.onNodeWithContentDescription("Whisper to $AI_NAME").performTextInput("half a thought")
        compose.runOnIdle { nav.open(Screen.Settings) }; compose.waitForIdle()
        compose.onNodeWithContentDescription("Whisper to $AI_NAME").assertDoesNotExist()
    }

    @Test fun aHalfTypedWhisperSurvivesAVisitToAnotherPage() {
        typeThenVisitSettings(whisper())
        compose.runOnIdle { nav.back() }; compose.waitForIdle()
        if (nav.current != Screen.IncognitoTask) compose.runOnIdle { openWhisper() }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Whisper to $AI_NAME").assertTextContains("half a thought", substring = true)
    }

    @Test fun aWhisperDraftIsGoneWhenTheWhisperEnds() {
        val st = whisper()
        val same = st.state.value.incognito
        typeThenVisitSettings(st)
        compose.runOnIdle { openWhisper() }; compose.waitForIdle()
        compose.onNodeWithContentDescription(END_WHISPER_BUTTON).performClick(); compose.waitForIdle()
        compose.onNodeWithText("End and forget").performClick(); compose.waitForIdle()
        st.set { it.copy(incognito = same) }
        compose.runOnIdle { openWhisper() }; compose.waitForIdle()
        compose.onNodeWithText("half a thought").assertDoesNotExist()
    }

    @Test fun aWhisperDraftIsGoneWhenThePcEndsTheWhisper() {
        val st = whisper()
        val same = st.state.value.incognito
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); openWhisper()
        compose.onNodeWithContentDescription("Whisper to $AI_NAME").performTextInput("half a thought")
        st.set { it.copy(incognito = null) }; compose.waitForIdle()
        st.set { it.copy(incognito = same) }; compose.waitForIdle()
        compose.onNodeWithText("half a thought").assertDoesNotExist()
    }

    private fun scrolled() = compose.onNode(hasScrollAction() and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasText("Line 1 ", substring = true)))
        .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]

    @Test fun theWhisperChatStaysPutWhileYouReadEarlierText() {
        fun long(lines: Int) = listOf(talk.first(), TaskMessage("w1-1", true, (1..lines).joinToString("\n\n") { "Line $it of the answer." }))
        val st = whisper(long(60), working = true)
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(st, nav) } }
        compose.waitForIdle(); openWhisper()
        fun grow(lines: Int) { st.set { it.copy(incognito = it.incognito!!.copy(messages = long(lines), reply = "$lines")) }; compose.waitForIdle() }
        grow(70)
        assertEquals("resting at the end, it follows", scrolled().maxValue(), scrolled().value(), 1f)
        compose.onNode(hasScrollAction() and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasText("Line 1 ", substring = true)))
            .performTouchInput { swipeDown() }
        compose.waitForIdle()
        val read = scrolled().value()
        assertTrue("scrolled up", read < scrolled().maxValue() - 200f)
        grow(80)
        assertEquals("the view stays where you read", read, scrolled().value(), 1f)
    }

    @get:Rule val tmp = TemporaryFolder()

    /** A PC that is never reached: everything waits on the phone. */
    private object NoPc : LinkApi {
        override fun start(key: ByteArray, relays: Boolean) = 1L
        override fun stop(handle: Long) {}
        override fun addHint(handle: Long, addr: String) {}
        override fun pairStart(handle: Long, code: String, phoneName: String) = "{}"
        override fun pairFinish(handle: Long, code: String, timeoutMs: Long) = "{}"
        override fun connect(handle: Long, pcId: String) = "Couldn't connect."
        override fun call(handle: Long, json: String) = -1L
        override fun nextEvent(handle: Long, timeoutMs: Long): String? { Thread.sleep(minOf(timeoutMs, 50)); return null }
        override fun connected(handle: Long) = false
        override fun networkChanged(handle: Long) {}
        override fun endedBecause(handle: Long) = ""
    }

    private class Plain : Vault.Codec {
        override fun seal(text: String): ByteArray = text.toByteArray()
        override fun open(bytes: ByteArray) = String(bytes)
    }

    @Test fun aReplyUnderAWaitingTaskIsNotMarkedSent() {
        val file = File(tmp.root, "link.vault")
        fun vault() = Vault(File(file.path), Plain(), { ByteArray(32) }, tries = 1, pause = {})
        vault().let { v -> v.save(v.load().copy(pcId = "pc-1", pcName = "Test PC")) }
        val st = LinkStation(vault(), "0.21", relays = false, hints = emptyList(), secure = { true }, api = NoPc,
            projectStore = ProjectStore.InMemory(listOf("/p/garden" to "Garden planner")), modelStore = ModelStore.InMemory("auto"))
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        assertTrue(st.reply(id, "and the pots", typed = true))
        val reply = st.state.value.task(id)!!.messages.single { it.text == "and the pots" }
        assertTrue(reply.waiting)
        assertNull(reply.receipt)
        st.close()
    }
}
