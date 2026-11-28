package io.github.odnwks.mimir.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.odnwks.mimir.standalone.Skill
import io.github.odnwks.mimir.ui.theme.Palette
import io.github.odnwks.mimir.ui.theme.Type

const val SKILL_CHIP_TAG = "skill-chip"
const val SKILL_ROW_TAG = "skill-row"
const val SKILL_SHEET_TITLE = "Skill for this message"
const val SKILL_FOOT = "No skill needed for weather, quick facts or general knowledge: $AI_NAME handles those right away."

private val chipWords get() = Type.Small.copy(fontWeight = FontWeight.Bold)

/** The skill picked at [box]; another box starts with none. */
fun skillAt(nav: io.github.odnwks.mimir.nav.Navigator, box: String): Skill? = nav.skill.takeIf { nav.skillBox == box }

/** A tap on [box]'s bubble: the pick is this box's from here, and its sheet opens. */
fun chooseSkill(nav: io.github.odnwks.mimir.nav.Navigator, box: String) {
    if (nav.skillBox != box) { nav.skillBox = box; nav.skill = null }
    nav.openSheet(io.github.odnwks.mimir.nav.Sheet.ChatSkill)
}

/** [box]'s message was taken: the pick that went with it ([sent]) is used up; one picked since then stays. */
fun skillSent(nav: io.github.odnwks.mimir.nav.Navigator, box: String, sent: Skill? = nav.skill) { if (nav.skillBox == box && nav.skill == sent) nav.skill = null }

/** The bubble's width when there is only room for its icon. */
val SKILL_ICON_SIZE = 40.dp

/** The width the bubble needs for the skill's whole name (never shortened words that don't name it). */
@Composable
fun skillChipNeeds(skill: Skill?): Int {
    val words = rememberTextMeasurer().measure(skill?.title ?: "Skill", chipWords, maxLines = 1).size.width
    return words + with(LocalDensity.current) { 18.dp.roundToPx() }
}

/** "Skill", or the picked skill's name, highlighted; the longest form that fits, else the skill's icon. */
@Composable
fun SkillChip(skill: Skill?, onClick: () -> Unit) {
    BoxWithConstraints {
        val measurer = rememberTextMeasurer()
        val style = chipWords
        val padding = with(LocalDensity.current) { 18.dp.roundToPx() }
        val forms = if (skill == null) listOf("Skill") else listOf("Skill: ${skill.title}", skill.title)
        val words = forms.firstOrNull { measurer.measure(it, style, maxLines = 1).size.width <= constraints.maxWidth - padding }
        val shape = RoundedCornerShape(12.dp)
        Box(
            Modifier.testTag(SKILL_CHIP_TAG).heightIn(min = 40.dp).clip(shape).clickable(role = Role.Button, onClick = onClick)
                .semantics(mergeDescendants = true) { contentDescription = if (skill == null) "Skill: none. Choose" else "Skill: ${skill.title}. Change" },
            contentAlignment = Alignment.Center,
        ) {
            val look = Modifier.clip(shape).background(if (skill == null) Color.Transparent else Palette.BlueCard)
                .border(1.dp, if (skill == null) Palette.LineStrong else Palette.BlueBorder, shape)
            val tint = if (skill == null) Palette.Text else Palette.BlueText
            if (words != null) Text(words, style = style, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = look.padding(horizontal = 8.dp, vertical = 4.dp))
            else Box(Modifier.size(SKILL_ICON_SIZE), contentAlignment = Alignment.Center) {
                Box(look.padding(5.dp)) { Icon(skillIcon(skill), null, tint = tint, modifier = Modifier.size(18.dp)) }
            }
        }
    }
}

fun skillIcon(skill: Skill?): ImageVector = when (skill) {
    null -> Glyphs.SkillNone
    Skill.Deep -> Glyphs.SkillResearch
    Skill.Shopping -> Glyphs.SkillShopping
    Skill.Writing -> Glyphs.SkillWriting
    Skill.Teach -> Glyphs.SkillTeach
    Skill.People -> Glyphs.SkillPeople
    Skill.Summarize -> Glyphs.SkillSummarize
    Skill.Trace -> Glyphs.SkillTrace
}

/** None, then every skill that works today. */
@Composable
fun SkillRows(chosen: Skill?, onPick: (Skill?) -> Unit) {
    (listOf<Skill?>(null) + Skill.entries).forEach { s ->
        val on = s == chosen
        Row(
            Modifier.fillMaxWidth().testTag(SKILL_ROW_TAG).heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
                .background(if (on) Palette.BlueCard else Color.Transparent)
                .selectable(on, role = Role.RadioButton) { onPick(s) }.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(30.dp).background(Palette.Ground, CircleShape), contentAlignment = Alignment.Center) {
                Icon(skillIcon(s), null, tint = Palette.BlueText, modifier = Modifier.size(18.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(s?.title ?: "None", style = Type.BodyTight, color = Palette.Text)
                Text(s?.about ?: "Just answer", style = Type.Small, color = Palette.TextDim)
            }
            if (on) Icon(Glyphs.Check, "Picked", tint = Palette.BlueText, modifier = Modifier.size(20.dp))
        }
    }
    Column { Text(SKILL_FOOT, style = Type.Small, color = Palette.TextDim, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp)) }
}
