package io.github.odnwks.mimir.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.width
import io.github.odnwks.mimir.data.ChatEntry
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.Station
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.standalone.Skill
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** S3: every message box has the Skill bubble on its one row, right of the model chip. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w384dp-h824dp-xhdpi")
class S3SkillBoxTest {
    @get:Rule val compose = createComposeRule()
    private val nav = Navigator()

    private fun px(dp: Int) = dp * compose.density.density
    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun described(text: String) = compose.onNode(hasContentDescription(text, substring = true)).fetchSemanticsNode().boundsInRoot

    private fun row(width: Int, font: Float) {
        val skill = mutableStateOf<Skill?>(null)
        val words = "PC model · Thorough"
        val short = listOf("PC · Thorough", "PC model")
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, font), LocalReadAloud provides FakeReadAloud()) {
                MimirTheme(reduceMotion = true) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(width.dp - 24.dp)) {
                        MimirComposer(
                            "", {}, false, false, rememberVoiceInput(FakeStation()), onSend = {}, onStop = {},
                            attach = { RoundButton(Glyphs.Plus, "Attach", {}) },
                            chip = { OptionsChip(words, "Model and effort: $words. Change", shorter = short) {} },
                            skill = { SkillChip(skill.value) {} },
                            skillNeeds = skillChipNeeds(skill.value),
                            chipNeeds = optionsChipNeeds(words, short),
                        )
                    }
                }
            }
        }
        for (s in listOf(null, Skill.People)) {
            skill.value = s
            compose.waitForIdle()
            val what = "$width dp, text $font, ${s?.title ?: "no skill"}"
            val r = bounds(REPLY_ROW_TAG)
            val chip = described("Model and effort")
            val bubble = described("Skill:")
            assertTrue("$what: one row high (${r.height / compose.density.density} dp)", r.height <= px(49))
            assertTrue("$what: same row", bubble.center.y > chip.top && bubble.center.y < chip.bottom)
            assertTrue("$what: right of the chip ($bubble, $chip)", bubble.left >= chip.right)
            for (other in listOf("Attach", "Talk instead", "Send")) {
                val o = described(other)
                assertTrue("$what: chip clear of $other", !chip.overlaps(o))
                assertTrue("$what: bubble clear of $other", !bubble.overlaps(o))
            }
            // Positions along the row, from the nodes themselves: the model button, then the bubble, then the mic and Send.
            for (other in listOf("Talk instead", "Send")) {
                val o = described(other)
                if (bubble.center.y > o.top && bubble.center.y < o.bottom) assertTrue("$what: bubble ends before $other ($bubble, $o)", bubble.right <= o.left)
            }
            for (touched in listOf("Attach", "Send")) {
                val t = compose.onNode(hasContentDescription(touched, substring = true)).fetchSemanticsNode().touchBoundsInRoot
                assertTrue("$what: $touched is touched at 48 dp ($t)", t.width >= px(48) - 1 && t.height >= px(48) - 1)
            }
            // No words are cut: every text in the box that is drawn fits where it is.
            val texts = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            for (node in texts.fetchSemanticsNodes()) {
                val at = node.boundsInRoot
                if (at.top < r.top) continue
                val out = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(out)
                out.forEach { assertTrue("$what: '${it.layoutInput.text}' is cut", !it.isLineEllipsized(0)) }
            }
        }
    }

    @Test fun oneRowAt320() = row(320, 1f)
    @Test fun oneRowAt384() = row(384, 1f)
    @Test fun oneRowAt384LargeText() = row(384, 1.5f)

    /** A long model name with large text: the bubble goes above before the name is cut. */
    @Test fun aLongModelNameWithLargeTextMovesTheBubbleNotCutsTheName() {
        val words = "Mistral Nemotron · Thorough"
        val short = listOf("Mistral Nemotron")
        val width = mutableStateOf(320)
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, 1.5f), LocalReadAloud provides FakeReadAloud()) {
                MimirTheme(reduceMotion = true) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(width.value.dp)) {
                        MimirComposer(
                            "", {}, false, false, rememberVoiceInput(FakeStation()), onSend = {}, onStop = {},
                            attach = { RoundButton(Glyphs.Plus, "Attach", {}) },
                            chip = { OptionsChip(words, "Model and effort: $words. Change", shorter = short) {} },
                            skill = { SkillChip(null) {} },
                            skillNeeds = skillChipNeeds(null),
                            chipNeeds = optionsChipNeeds(words, short),
                        )
                    }
                }
            }
        }
        // Every box width where the name fits between + and the mic. Narrower than 320 dp it is wider than that whole space.
        for (w in 320..384 step 4) {
            width.value = w
            compose.waitForIdle()
            assertNothingCut(compose, compose.onNode(hasContentDescription("Model and effort", substring = true), useUnmergedTree = true).fetchSemanticsNode())
            val chip = described("Model and effort")
            val bubble = described("Skill:")
            assertTrue("$w dp: bubble right of the chip, or wholly above it ($bubble, $chip)", bubble.left >= chip.right || bubble.bottom <= chip.top)
            for (other in listOf("Attach", "Talk instead", "Send")) {
                val o = described(other)
                assertTrue("$w dp: clear of $other", !chip.overlaps(o) && !bubble.overlaps(o))
            }
        }
    }

    /** Holds the answer to a reply or a new task until the test gives it. */
    private class Slow(private val fake: FakeStation) : Station by fake {
        var answer: (() -> Unit)? = null
        override fun replyAsync(taskId: String, text: String, pictures: List<io.github.odnwks.mimir.standalone.TurnPicture>, files: List<io.github.odnwks.mimir.standalone.TurnFile>, typed: Boolean, done: (Boolean) -> Unit) {
            answer = { done(true) }
        }
        override fun startTaskAsync(
            text: String, project: String, incognito: Boolean, plan: Boolean, model: String?,
            pictures: List<io.github.odnwks.mimir.standalone.TurnPicture>, files: List<io.github.odnwks.mimir.standalone.TurnFile>, effort: String?,
            typed: Boolean, done: (String) -> Unit,
        ) {
            answer = { done(ExampleData.TASK_ALLOW) }
        }
    }

    private fun pickedWhileSending(station: Slow, label: String) {
        pick(Skill.Teach)
        send(label, "explain it")
        compose.onNodeWithContentDescription("Skill: Teach me. Change").performClick(); compose.waitForIdle()
        compose.onNodeWithText(Skill.Deep.title).performClick(); compose.waitForIdle()
        compose.runOnIdle { station.answer!!() }
        compose.waitForIdle()
        assertEquals(Skill.Deep, nav.skill)
    }

    @Test fun aSkillPickedWhileAReplyIsBeingSentStays() {
        val st = Slow(FakeStation())
        app(st, Screen.Task(ExampleData.TASK_ALLOW))
        pickedWhileSending(st, "Reply to this task")
    }

    @Test fun aSkillPickedWhileANewTaskIsStartingStays() {
        val st = Slow(FakeStation())
        val project = ExampleData.awake().projects.first().name
        app(st, Screen.Project(project))
        // The start opens the new task; the pick belongs to the project's box until another is chosen.
        pickedWhileSending(st, "New task in $project")
    }

    @Test fun statusWithASkillPickedGoesToTheTask() {
        val st = FakeStation()
        app(st, Screen.Task(ExampleData.TASK_ALLOW))
        pick(Skill.Teach)
        send("Reply to this task", "status")
        assertEquals("status" to Skill.Teach, st.replied.lastOrNull()?.let { Skill.split(it) })
        compose.onNodeWithContentDescription("Skill: none. Choose").assertExists()
    }

    private fun app(station: Station, screen: Screen?) {
        compose.setContent { CompositionLocalProvider(LocalReadAloud provides FakeReadAloud()) { MimirTheme(reduceMotion = true) { AppRoot(station, nav) } } }
        compose.waitForIdle()
        if (screen != null) { nav.open(screen); compose.waitForIdle() }
    }

    private fun pick(skill: Skill) {
        compose.onNodeWithContentDescription("Skill: none. Choose").performClick(); compose.waitForIdle()
        compose.onNodeWithText(skill.title).performClick(); compose.waitForIdle()
        compose.onNodeWithContentDescription("Skill: ${skill.title}. Change").assertExists()
    }

    private fun send(label: String, words: String) {
        compose.onNodeWithContentDescription(label).performTextInput(words); compose.waitForIdle()
        compose.onNodeWithContentDescription("Send").performClick(); compose.waitForIdle()
    }

    @Test fun aTaskReplySendsItsSkillAndThenHasNone() {
        val st = FakeStation()
        app(st, Screen.Task(ExampleData.TASK_ALLOW))
        pick(Skill.Teach)
        send("Reply to this task", "explain it")
        assertEquals("explain it" to Skill.Teach, Skill.split(st.replied.last()))
        compose.onNodeWithContentDescription("Skill: none. Choose").assertExists()
        compose.onNodeWithText("Skill: Teach me", substring = true).assertExists()
    }

    @Test fun aReplyNotTakenKeepsTheSkill() {
        val fake = FakeStation()
        val refusing = object : Station by fake {
            override fun replyAsync(taskId: String, text: String, pictures: List<io.github.odnwks.mimir.standalone.TurnPicture>, files: List<io.github.odnwks.mimir.standalone.TurnFile>, typed: Boolean, done: (Boolean) -> Unit) = done(false)
        }
        app(refusing, Screen.Task(ExampleData.TASK_ALLOW))
        pick(Skill.Teach)
        send("Reply to this task", "explain it")
        compose.onNodeWithContentDescription("Skill: Teach me. Change").assertExists()
        // Another box starts with none.
        nav.open(Screen.Project(ExampleData.awake().projects.first().name)); compose.waitForIdle()
        compose.onNodeWithContentDescription("Skill: none. Choose").assertExists()
    }

    @Test fun aProjectsNewTaskTakesTheSkillAndIsNamedFromThePersonsWords() {
        val st = FakeStation()
        val project = st.state.value.projects.first().name
        app(st, Screen.Project(project))
        pick(Skill.Deep)
        send("New task in $project", "solar panels")
        val task = st.state.value.tasks.last()
        assertEquals("solar panels" to Skill.Deep, Skill.split(task.messages.first().text))
        assertEquals("solar panels", task.title)
        assertEquals(null, nav.skill)
    }

    @Test fun theOlderPcsChatBoxSendsItsSkill() {
        val st = FakeStation()
        app(st, null)
        pick(Skill.Trace)
        send("Message Mímir", "the moon is hollow")
        val mine = st.state.value.chat.filterIsInstance<ChatEntry.Mine>().last()
        assertEquals("the moon is hollow" to Skill.Trace, Skill.split(mine.text))
        compose.onNodeWithContentDescription("Skill: none. Choose").assertExists()
        compose.onNodeWithText("Skill: Trace a claim", substring = true).assertExists()
    }

    @Test fun theEffortWordGoesBeforeThePickedSkillsName() {
        val words = "PC model · Thorough"
        val short = listOf(words, "PC model")
        compose.setContent {
            CompositionLocalProvider(LocalReadAloud provides FakeReadAloud()) {
                MimirTheme(reduceMotion = true) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(360.dp)) {
                        MimirComposer(
                            "", {}, false, false, rememberVoiceInput(FakeStation()), onSend = {}, onStop = {},
                            attach = { RoundButton(Glyphs.Plus, "Attach", {}) },
                            chip = { OptionsChip(words, "Model and effort: $words. Change", shorter = short) {} },
                            skill = { SkillChip(Skill.Teach) {} },
                            skillNeeds = skillChipNeeds(Skill.Teach),
                            chipNeeds = optionsChipNeeds(words, short),
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("PC model", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Teach me", substring = true, useUnmergedTree = true).assertExists()
    }

    private fun whisperTask(station: FakeStation): FakeStation = station.also {
        it.set { s -> s.copy(incognito = io.github.odnwks.mimir.data.IncognitoTask("Tax letter", "General", "Qwen 3.6", "read it", "", "Play", id = "w1")) }
    }

    private fun rightOfCentreRow(sendLabel: String) {
        val bubble = described("Skill:")
        val send = described(sendLabel)
        assertTrue("bubble on Send's row ($bubble, $send)", bubble.center.y > send.top && bubble.center.y < send.bottom)
        assertTrue("bubble clear of Send", bubble.right <= send.left)
    }

    @Test fun theWhisperScreensReplySendsItsSkill() {
        val st = whisperTask(FakeStation())
        app(st, Screen.IncognitoTask)
        pick(Skill.Teach)
        compose.onNodeWithContentDescription("Reply to this Whisper task").performTextInput("explain it"); compose.waitForIdle()
        rightOfCentreRow("Send reply")
        compose.onNodeWithContentDescription("Send reply").performClick(); compose.waitForIdle()
        assertEquals("explain it" to Skill.Teach, Skill.split(st.replied.last()))
        compose.onNodeWithContentDescription("Skill: none. Choose").assertExists()
    }

    @Test fun aWhisperReplyNotTakenKeepsTheWordsAndTheSkill() {
        val fake = whisperTask(FakeStation())
        val refusing = object : Station by fake {
            override fun reply(taskId: String, text: String, pictures: List<io.github.odnwks.mimir.standalone.TurnPicture>, files: List<io.github.odnwks.mimir.standalone.TurnFile>, typed: Boolean) = false
        }
        app(refusing, Screen.IncognitoTask)
        pick(Skill.Teach)
        compose.onNodeWithContentDescription("Reply to this Whisper task").performTextInput("explain it"); compose.waitForIdle()
        compose.onNodeWithContentDescription("Send reply").performClick(); compose.waitForIdle()
        compose.onNodeWithText("explain it").assertExists()
        compose.onNodeWithContentDescription("Skill: Teach me. Change").assertExists()
    }

    @get:Rule val tmp = org.junit.rules.TemporaryFolder()

    @Test fun thePhoneModelsChatBoxSendsItsSkill() {
        val engine = testEngine(tmp.newFolder(), ready = true)
        val station = FakeStation(io.github.odnwks.mimir.data.LinkStation.empty("test").copy(paired = false))
        compose.setContent { CompositionLocalProvider(LocalReadAloud provides FakeReadAloud(), LocalPhoneEngine provides engine) { MimirTheme(reduceMotion = true) { AppRoot(station, nav) } } }
        compose.waitForIdle()
        nav.open(Screen.Standalone); compose.waitForIdle()
        pick(Skill.Teach)
        compose.onNodeWithContentDescription("Message Mímir").performTextInput("explain it"); compose.waitForIdle()
        rightOfCentreRow("Send")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitUntil(5000) { !engine.state.value.writing }
        compose.waitForIdle()
        val mine = engine.state.value.chat.turns.first()
        assertEquals("explain it" to Skill.Teach.id, mine.text to mine.skill)
        compose.onNodeWithContentDescription("Skill: none. Choose").assertExists()
    }

    @Test fun aShortenedModelNameDoesNotEndInAComma() = assertEquals("Auto", chipShort("Auto, stronger", 12))

    @Test fun aSkillWithNoWordsStillComesApart() {
        assertEquals("" to Skill.Summarize, Skill.split(Skill.withWords("", Skill.Summarize)))
        assertEquals("Skill: Summarize", Skill.shown(Skill.withWords("", Skill.Summarize)))
    }
}
