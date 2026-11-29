package io.github.odnwks.mimir.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.Station
import io.github.odnwks.mimir.data.StationState
import io.github.odnwks.mimir.data.TaskMessage
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.nav.Sheet
import io.github.odnwks.mimir.ui.theme.ChatTextSize
import io.github.odnwks.mimir.ui.theme.Motion
import io.github.odnwks.mimir.ui.theme.Palette
import io.github.odnwks.mimir.ui.theme.Type
import io.github.odnwks.mimir.ui.theme.motionSpec
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** The small line under the Whisper bar: where it is answered, and that nothing is kept. */
fun whisperOnPcLine(model: String): String =
    (model.trim().takeIf { it.isNotEmpty() }?.let { "$it, on your PC" } ?: "On your PC") + " · nothing is kept"

/**
 * A Whisper answered on the PC. It looks and works like the chat it was started from (R11, 0.11 item 1: an
 * everyday question must stay a chat, not become a task): teal, the Whisper bar with End, the card that says
 * nothing is kept, the whole conversation in chat bubbles, and the chat's own box. On the PC it runs as a
 * private task that is forgotten when it ends.
 */
@Composable
fun IncognitoTaskScreen(state: StationState, station: Station, nav: Navigator) {
    NoScreenshots()
    val task = state.incognito ?: run {
        LaunchedEffect(Unit) { nav.keepPcWhisper(null) }
        return MissingScreen("The Whisper has ended", nav)
    }
    LaunchedEffect(task.id) { nav.keepPcWhisper(task.id) }
    // In memory only: a Whisper's words are never kept, not even in the screen's saved state.
    var draft by nav.pcWhisperDraft()
    val shown = task.messages.ifEmpty {
        listOfNotNull(
            TaskMessage("${task.id}-ask", false, task.prompt).takeIf { task.prompt.isNotEmpty() },
            TaskMessage("${task.id}-reply", true, task.reply).takeIf { task.reply.isNotEmpty() },
        )
    }
    val ask = state.needsYou.firstOrNull { it.taskId == task.id && task.id.isNotEmpty() }
    Column(Modifier.fillMaxSize().background(WhisperTint.Ground).imePadding()) {
        WhisperTopBar(onEnd = { nav.openSheet(Sheet.EndIncognito) })
        Text(
            whisperOnPcLine(task.model), style = Type.Small, color = Palette.TextDim, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
        )
        val scroll = rememberScrollState()
        // The task screen's rule ([restsOnEnd], [followsBottom]): the view follows new words only while it rests
        // on its end, so a person reading earlier text is left there.
        var atBottom by remember { mutableStateOf(true) }
        val atBottomPx = with(LocalDensity.current) { 48.dp.roundToPx() }
        LaunchedEffect(scroll) {
            var byHand = false
            var from = 0
            launch {
                scroll.interactionSource.interactions.collect {
                    if (it is DragInteraction.Start) { byHand = true; from = scroll.value }
                    // A finger that moved nothing took nothing off the end.
                    else if ((it is DragInteraction.Stop || it is DragInteraction.Cancel) && scroll.value == from && !scroll.isScrollInProgress) byHand = false
                }
            }
            snapshotFlow { scroll.isScrollInProgress }.collect { moving ->
                if (!moving) {
                    atBottom = restsOnEnd(atBottom, scroll.value >= scroll.maxValue - atBottomPx, byHand || scroll.lastScrolledBackward)
                    byHand = false
                }
            }
        }
        LaunchedEffect(scroll) {
            snapshotFlow { scroll.maxValue }.collectLatest { end -> if (end != Int.MAX_VALUE && atBottom) scroll.animateScrollTo(end) }
        }
        // The person's own message brings the view back to the end.
        LaunchedEffect(shown.size) {
            if (followsBottom(atBottom, shown.lastOrNull()?.fromClaude == false, false)) {
                atBottom = true
                withFrameNanos { }
                withFrameNanos { }
                scroll.animateScrollTo(scroll.maxValue)
            }
        }
        ChatTextSize {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                WhisperCard(web = false, paired = true)
                shown.forEach { m ->
                    when {
                        m.note -> Text(m.text, style = Type.Small, color = Palette.TextDim)
                        m.fromClaude -> {
                            val writing = task.working && m == shown.last()
                            // A Whisper is read by the phone's own voice only; its links never open.
                            Answer(markdownPlain(m.text), "whisper-${m.id}", openSources = false, buttons = !writing) {
                                MarkdownText(m.text, style = ChatLook.MessageText, color = Palette.Text, linksOpen = false)
                            }
                        }
                        else -> OwnMessage(io.github.odnwks.mimir.standalone.Skill.shown(m.text), bubble = WhisperTint.Bubble, id = "whisper-${m.id}")
                    }
                }
                if (task.working && ask == null && shown.lastOrNull()?.fromClaude != true) ThinkingBubble()
                if (ask != null) Panel(background = Palette.WhisperPanel, border = Palette.WhisperReplyLine, spacing = 10.dp) {
                    Text(task.asking ?: ask.text, style = Type.Label.copy(fontWeight = FontWeight.SemiBold), color = Palette.WhisperTitle)
                    BigButton("Allow", Look.Whisper, { station.answer(ask.id, io.github.odnwks.mimir.data.Answer.Allow) }, height = 48.dp)
                    BigButton("Don't allow", Look.WhisperOutline, { station.answer(ask.id, io.github.odnwks.mimir.data.Answer.DontAllow) }, height = 48.dp)
                }
            }
        }
        val voice = rememberVoiceInput(null, whisper = true)
        VoicePanel(voice, heard = { draft = withHeard(draft, it) }, Modifier.padding(top = 4.dp))
        // The chat's own box, with the skill bubble on its row.
        val skillBox = "whisper-task-${task.id}"
        val skill = skillAt(nav, skillBox)
        NoKeyboardLearning(true) {
            MimirComposer(
                draft, { draft = it },
                waiting = task.id.isEmpty(), writing = task.working, voice = voice,
                onSend = {
                    // A reply that was not taken (the PC is away) keeps its words and its skill.
                    if (draft.isNotBlank() && task.id.isNotEmpty() && station.reply(task.id, io.github.odnwks.mimir.standalone.Skill.withWords(draft.trim(), skill), typed = true)) {
                        skillSent(nav, skillBox); draft = ""
                    }
                },
                skill = { SkillChip(skill) { chooseSkill(nav, skillBox) } },
                skillNeeds = skillChipNeeds(skill),
                onStop = { station.stopTask(task.id) },
                whisper = true, waitHint = false, focusOk = nav.sheet == null,
                modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
            )
        }
    }
}

/** Incognito screens can't be captured: no screenshots, no preview in recent apps. */
@Composable
fun NoScreenshots() {
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity ?: return
    androidx.compose.runtime.DisposableEffect(activity) {
        activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
