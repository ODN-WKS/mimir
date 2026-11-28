package io.github.odnwks.mimir.ui

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Build
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Settings › Look and size › "Full screen": off unless chosen. */
const val FULL_SCREEN = "full_screen"

fun fullScreenOn(ctx: Context): Boolean = ctx.getSharedPreferences(PHONE_CHAT_PREFS, 0).getBoolean(FULL_SCREEN, false)

/**
 * What full screen does to Android's top bar and bottom buttons. Only the top bar is hidden: with the
 * bottom one hidden too, every back swipe or back press first brought both back down for a moment
 * (owner, 2026-11-28, on the S25: "the phone's status bar drops down ... every time").
 */
internal interface SystemBars {
    /** A swipe from the top edge shows the top bar for a moment, then it hides again. */
    fun showOnlyOnSwipe()
    fun hideTop()
    fun showBottom()
    fun show()
}

internal fun applyFullScreen(on: Boolean, bars: SystemBars) {
    if (on) { bars.showOnlyOnSwipe(); bars.showBottom(); bars.hideTop() } else bars.show()
}

/** The window as the setting says now. Safe to call again and again (every time the window gets focus back). */
fun Activity.applyFullScreen() {
    val on = fullScreenOn(this)
    val c = WindowCompat.getInsetsController(window, window.decorView)
    applyFullScreen(on, object : SystemBars {
        override fun showOnlyOnSwipe() { c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
        override fun hideTop() = c.hide(WindowInsetsCompat.Type.statusBars())
        override fun showBottom() = c.show(WindowInsetsCompat.Type.navigationBars())
        override fun show() = c.show(WindowInsetsCompat.Type.systemBars())
    })
}

/** The switch as it is now; it changes the moment the setting does. */
@Composable
fun rememberFullScreen(): Boolean {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences(PHONE_CHAT_PREFS, 0) }
    var on by remember(prefs) { mutableStateOf(prefs.getBoolean(FULL_SCREEN, false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key -> if (key == FULL_SCREEN) on = p.getBoolean(FULL_SCREEN, false) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        on = prefs.getBoolean(FULL_SCREEN, false)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return on
}

/** A stand-in camera cut-out in window pixels (checks); null means the window's own. */
val LocalCameraHole = compositionLocalOf<List<Rect>?> { null }

/**
 * The strip where Android's top bar was, as Mímir's top rows see it. [hole]: a camera hole in the middle of
 * the top edge (window pixels, with its margin), which a row goes around. [start] and [end]: room to leave
 * at the sides for a hole in a corner or a rounded corner. All empty with full screen off.
 */
data class TopStrip(val on: Boolean = false, val hole: Rect? = null, val start: Dp = 0.dp, val end: Dp = 0.dp, val holeBottom: Dp = 0.dp, val holeLeft: Dp = Dp.Infinity) {
    /** A top row's own space above it: none in full screen, so it reaches the very top. */
    fun top(usual: Dp): Dp = if (on) 0.dp else usual

    /** The strip for a pane: side room only where the pane reaches that edge of the window. */
    fun pane(atStart: Boolean, atEnd: Boolean): TopStrip = copy(start = if (atStart) start else 0.dp, end = if (atEnd) end else 0.dp)
}

val LocalTopStrip = compositionLocalOf { TopStrip() }

@Composable
fun rememberTopStrip(): TopStrip {
    if (!rememberFullScreen()) return TopStrip()
    val density = LocalDensity.current
    val view = LocalView.current
    val width = LocalWindowInfo.current.containerSize.width
    // Read so that a cut-out arriving after the first frame (or a turned screen) is read again.
    WindowInsets.displayCutout.getTop(density)
    val insets = ViewCompat.getRootWindowInsets(view)
    val holes = (LocalCameraHole.current ?: insets?.displayCutout?.boundingRects.orEmpty()).filter { it.top <= 0 && !it.isEmpty }
    val corner = if (Build.VERSION.SDK_INT >= 31) {
        view.rootWindowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
    } else 0
    return with(density) { topStrip(holes, width, corner.toFloat(), 4.dp.toPx(), 48.dp.toPx(), 8.dp.toPx()).let { s ->
        TopStrip(true, s.hole, s.start.toDp(), s.end.toDp(), s.bottom.toDp(), holes.minOfOrNull { it.left }?.toDp() ?: Dp.Infinity)
    } }
}

internal class StripPx(val hole: Rect?, val start: Float, val end: Float, val bottom: Int)

/** Sorts the top edge's holes into the middle one (gone around) and corner ones (room left at that side). */
internal fun topStrip(holes: List<Rect>, width: Int, corner: Float, margin: Float, cornerZone: Float, high: Float): StripPx {
    // How far a rounded corner reaches in, [high] below the top; a row's own side space covers the first [high].
    val round = if (corner > high) (corner - kotlin.math.sqrt(corner * corner - (corner - high) * (corner - high)) - high).coerceAtLeast(0f) else 0f
    var start = round
    var end = round
    var middle: Rect? = null
    var bottom = 0
    holes.forEach { h ->
        val m = margin.toInt()
        val wide = Rect(h.left - m, 0, h.right + m, h.bottom + m)
        bottom = maxOf(bottom, wide.bottom)
        when {
            h.left < cornerZone -> start = maxOf(start, wide.right.toFloat())
            h.right > width - cornerZone -> end = maxOf(end, (width - wide.left).toFloat())
            else -> middle = wide
        }
    }
    return StripPx(middle, start, end, bottom)
}

/**
 * A top row around a camera hole in the middle: [left] has the room left of the hole, [right] the room
 * right of it. A row the hole is not over is laid out with [left] taking what [right] leaves.
 */
@Composable
fun AroundHole(hole: Rect, left: @Composable () -> Unit, right: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val window = LocalWindowInfo.current.containerSize.width
    val at = rememberRowStart()
    Layout(listOf(left, right), modifier.then(at.modifier)) { (lefts, rights), limits ->
        val w = limits.maxWidth
        val off = at.start(w, window)
        val over = hole.right - off > 0 && hole.left - off < w
        val b = rights.map { it.measure(Constraints(maxWidth = if (over) (w - (hole.right - off)).coerceAtLeast(0) else w)) }
        val most = if (over) (hole.left - off).coerceAtLeast(0) else (w - (b.maxOfOrNull { it.width } ?: 0)).coerceAtLeast(0)
        val a = lefts.map { it.measure(Constraints(maxWidth = most)) }
        val h = maxOf((a + b).maxOfOrNull { it.height } ?: 0, if (over) hole.bottom else 0, limits.minHeight)
        layout(w, h) {
            a.forEach { it.placeRelative(0, (h - it.height) / 2) }
            b.forEach { it.placeRelative(w - it.width, (h - it.height) / 2) }
        }
    }
}

/**
 * Where a row starts in the window. A row as wide as the window starts at its edge (so a page sliding in
 * is not laid out again on every frame); a narrower one (beside the menu, a tablet's pane) is asked.
 */
class RowStart(val modifier: Modifier, private val measured: () -> Int) {
    fun start(width: Int, window: Int): Int = if (width >= window) 0 else measured()
}

@Composable
fun rememberRowStart(): RowStart {
    var x by remember { mutableIntStateOf(0) }
    return remember { RowStart(Modifier.onGloballyPositioned { x = it.positionInWindow().x.toInt() }) { x } }
}

/**
 * One line or more of words that are made smaller rather than broken in the middle of a word, down to
 * half size; with even less room they end in "…".
 */
@Composable
fun FitWords(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val longest = text.split(' ').maxOf { measurer.measure(it, style, softWrap = false).size.width }
        val room = constraints.maxWidth
        val fit = if (longest <= room || longest == 0) 1f else room.toFloat() / longest * 0.96f
        val short = fit < 0.5f
        val scale = fit.coerceAtLeast(0.5f)
        Text(text, style = style.copy(fontSize = style.fontSize * scale, lineHeight = style.lineHeight * scale), color = color,
            maxLines = if (short) 1 else Int.MAX_VALUE, softWrap = !short, overflow = if (short) TextOverflow.Ellipsis else TextOverflow.Clip, modifier = Modifier.semantics { heading() })
    }
}
