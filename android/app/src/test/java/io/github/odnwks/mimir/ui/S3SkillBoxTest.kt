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

    @Test fun aShortenedModelNameDoesNotEndInAComma() = assertEquals("Auto", chipShort("Auto, stronger", 12))

    @Test fun aSkillWithNoWordsStillComesApart() {
        assertEquals("" to Skill.Summarize, Skill.split(Skill.withWords("", Skill.Summarize)))
        assertEquals("Skill: Summarize", Skill.shown(Skill.withWords("", Skill.Summarize)))
    }
}
