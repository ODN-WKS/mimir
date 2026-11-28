package io.github.odnwks.mimir.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.standalone.Skill
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * P46 walk, problem 2: a picked skill showed shortened words ("Research", "People say") that don't
 * name it. At the phone widths the walk used.
 *
 * The owner's word of 2026-11-28 changed the rule ("to the right of the model bubble", one row): the
 * bubble no longer has a line of its own, so a name that does not fit shows as the skill's icon.
 * Still protected: a name that fits is shown whole, nothing is cut, the model's name stays in sight
 * and the spoken description always names the picked skill.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class P46F1SkillNameTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private val nav = Navigator()

    private fun words(n: SemanticsNode): List<String> =
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.children.flatMap { words(it) }

    private fun bounds(m: androidx.compose.ui.test.SemanticsMatcher) = compose.onNode(m, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun everySkillThatFitsShowsItsWholeName() {
        val engine = testEngine(tmp.newFolder(), ready = true)
        val model = mutableStateOf("")
        val needs = mutableMapOf<Skill, Int>()
        var modelNeeds = 0
        compose.setContent {
            CompositionLocalProvider(LocalPhoneEngine provides engine) {
                MimirTheme(reduceMotion = true) {
                    Skill.entries.forEach { needs[it] = skillChipNeeds(it) }
                    modelNeeds = optionsChipNeeds(model.value, emptyList())
                    PhoneChat(engine, nav)
                }
            }
        }
        compose.waitForIdle()
        val chip = hasContentDescription("Model and effort: ", substring = true)
        val name = chipShort(compose.onNode(chip).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].first().removePrefix("Model and effort: ").substringBefore(" · "))
        compose.runOnIdle { model.value = name }
        for (skill in Skill.entries) {
            compose.runOnIdle { nav.skill = skill }
            compose.waitForIdle()
            val bubble = compose.onNodeWithTag(SKILL_CHIP_TAG, useUnmergedTree = true).fetchSemanticsNode()
            assertEquals(listOf("Skill: ${skill.title}. Change"), bubble.config.getOrNull(SemanticsProperties.ContentDescription))
            val shown = words(bubble)
            assertTrue("$skill shows $shown", shown.isEmpty() || shown == listOf("Skill: ${skill.title}") || shown == listOf(skill.title))
            val dp = compose.density.density
            val room = bounds(hasContentDescription("Talk instead of typing")).left - bounds(hasTestTag(REPLY_ROW_TAG)).left - 48 * dp
            if (shown.isEmpty()) assertTrue("$skill fits ($room px) but shows only its icon", room - 6 * dp - needs.getValue(skill) < modelNeeds)
            val modelWords = words(compose.onNode(chip).fetchSemanticsNode())
            assertTrue("$skill: the model's name is in sight ($modelWords)", modelWords.any { it.startsWith(name) })
            assertNothingCut(compose, bubble, compose.onNode(chip, useUnmergedTree = true).fetchSemanticsNode())
        }
    }

    @Config(qualifiers = "w384dp-h832dp-xxhdpi")
    @Test fun at384dpThePickedSkillThatFitsShowsItsWholeName() = everySkillThatFitsShowsItsWholeName()

    @Config(qualifiers = "w339dp-h734dp-xxxhdpi")
    @Test fun at339dpThePickedSkillThatFitsShowsItsWholeName() = everySkillThatFitsShowsItsWholeName()
}

/** No words in these nodes, or under them, are cut short. */
internal fun assertNothingCut(rule: androidx.compose.ui.test.junit4.ComposeTestRule, vararg nodes: SemanticsNode) {
    for (n in nodes) {
        val out = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        rule.runOnIdle { n.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)?.action?.invoke(out) }
        out.forEach { assertTrue("'${it.layoutInput.text}' is cut", !it.isLineEllipsized(0)) }
        assertNothingCut(rule, *n.children.toTypedArray())
    }
}
