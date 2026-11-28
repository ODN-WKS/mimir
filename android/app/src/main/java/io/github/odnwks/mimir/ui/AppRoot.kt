package io.github.odnwks.mimir.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import io.github.odnwks.mimir.nav.Tab
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.odnwks.mimir.data.Station
import io.github.odnwks.mimir.nav.Move
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.nav.TapPoint
import io.github.odnwks.mimir.standalone.Engine
import androidx.compose.ui.platform.LocalContext
import io.github.odnwks.mimir.ui.theme.LocalReduceMotion
import io.github.odnwks.mimir.ui.theme.Motion
import io.github.odnwks.mimir.ui.theme.Palette
import io.github.odnwks.mimir.ui.theme.motionSpec
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import io.github.odnwks.mimir.ui.adaptive.Centered
import io.github.odnwks.mimir.ui.adaptive.Limits
import io.github.odnwks.mimir.ui.adaptive.LocalAskTick
import io.github.odnwks.mimir.ui.adaptive.LocalPaneBack
import io.github.odnwks.mimir.ui.adaptive.PaneContent
import io.github.odnwks.mimir.ui.adaptive.PanePlaceholder
import io.github.odnwks.mimir.ui.adaptive.PaneRules
import io.github.odnwks.mimir.ui.adaptive.Rail
import io.github.odnwks.mimir.ui.adaptive.RailItem
import io.github.odnwks.mimir.ui.adaptive.Shortcut
import io.github.odnwks.mimir.ui.adaptive.escBack
import io.github.odnwks.mimir.ui.adaptive.keyboardAttached
import io.github.odnwks.mimir.ui.adaptive.rememberWindowShape
import io.github.odnwks.mimir.ui.adaptive.shortcuts
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** The whole app: the current screen, the bottom bar, the sheets, and short stand-in notes. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AppRoot(station: Station, nav: Navigator, chatDraft: String = "", standaloneOk: Boolean = true) {
    val stationState by station.state.collectAsStateWithLifecycle()
    // Opening the app: no box takes the cursor until the person touches it (set before any box is drawn).
    remember(nav) { nav.keyboard.appStarted() }
    // A task being deleted (Undo still showing) is out of every list at once, not only the project page.
    val hidden = nav.hiddenTasks.toList()
    val state = remember(stationState, hidden) { stationState.without(hidden) }
    val tracker = remember { TapTracker() }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val standIn: (String) -> Unit = { text ->
        scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(text) }
    }
    val appCtx = LocalContext.current.applicationContext
    // A delete the person confirmed but the app was closed before it was sent: send it now.
    LaunchedEffect(Unit) {
        val pending = PendingDeletes.all(appCtx)
        nav.hiddenTasks.addAll(pending.filter { it !in nav.hiddenTasks })
        pending.forEach { id -> sendDelete(station, nav, appCtx, id, standIn) }
    }
    val reduce = LocalReduceMotion.current
    val saveable = rememberSaveableStateHolder()
    // One read-aloud speed for the PC's voice and the phone's (Settings › Voice).
    val voice = rememberReadAloud()
    // The saved speed goes to the player when the app opens; until the player has it, the
    // player's own 1x must not overwrite it. After that, the player's speed is the one saved.
    val savedSpeed = remember { io.github.odnwks.mimir.audio.ReadSpeed.snap(voice.speed) }
    var speedRestored by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { station.setSpeed(savedSpeed) }
    LaunchedEffect(state.player.speed) {
        if (!speedRestored && kotlin.math.abs(state.player.speed - savedSpeed) > 0.001f) return@LaunchedEffect
        speedRestored = true
        voice.speed = state.player.speed
    }

    // Forget the scroll positions and drafts of screens that left the back stack.
    // The right pane keeps its own keys: for a frame, an item moving between the panes is drawn in both.
    val liveKeys: Set<Any> = nav.stack.map { it.key }.toSet() + nav.detail.map { "right-${it.key}" }
    val seenKeys = remember { mutableSetOf<Any>() }
    LaunchedEffect(liveKeys) {
        (seenKeys - liveKeys).forEach { saveable.removeState(it) }
        seenKeys.retainAll(liveKeys)
        seenKeys.addAll(liveKeys)
    }

    // A second Back before the screen has redrawn still lands here: it withdraws the menu just asked for.
    BackHandler(enabled = nav.canGoBack) { if (nav.menuAsked) nav.menuAskTaken() else nav.back() }
    // The eye's startup animation: once per app start, only when the app opens on the home screen.
    val startup = rememberEyeStartup(opensOnHome = nav.stack.size == 1 && nav.current == Screen.Chat)

    // The undo bar: one thing at a time; a new one ends the old one's wait (it's done for good).
    var undoable by remember { mutableStateOf<Undoable?>(null) }
    var undoLeft by remember { mutableIntStateOf(0) }
    LaunchedEffect(undoable) {
        val u = undoable ?: return@LaunchedEffect
        // PHU-25: 8-second undo bar (was 10).
        for (left in 8 downTo 1) { undoLeft = left; kotlinx.coroutines.delay(1000) }
        if (undoable === u) { undoable = null; u.later() }
    }
    val offerUndo: (Undoable) -> Unit = { u -> undoable?.later(); undoable = u }
    val prefsContext = LocalContext.current
    val rowKeep = remember { RowKeep(prefsContext.getSharedPreferences(MenuFold.PREFS, 0)) }
    val menuFold = remember { MenuFold(prefsContext.getSharedPreferences(MenuFold.PREFS, 0)) }
    val strip = rememberTopStrip()
    CompositionLocalProvider(LocalTopStrip provides strip, LocalRowKeep provides rowKeep, LocalMenuFold provides menuFold, LocalStandIn provides standIn, LocalTapTracker provides tracker, LocalStandaloneOk provides standaloneOk, LocalUndo provides offerUndo, LocalOpenPage provides { url: String -> nav.open(Screen.Browse(url)) }, LocalEyeStartup provides startup, LocalKeyboardHold provides nav.keyboard) {
        // Leaving (home, recents, another app): the box lets go, so coming back never brings the keyboard up.
        val putKeyboardAway = rememberPutKeyboardAway(nav.keyboard)
        androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) { putKeyboardAway() }
        Box(
            Modifier.fillMaxSize().background(Palette.Ground)
                // Sideways, the system's buttons and the camera cut-out sit at the sides: nothing goes under them.
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal))
                .pointerInput(Unit) {
                    // Remember where each touch starts (without taking it), so a tapped card can grow from there.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        nav.keyboard.release() // the person is here and doing something
                        tracker.last = TapPoint(down.position.x / size.width, down.position.y / size.height)
                        startup.onTouch() // a touch anywhere skips the startup animation at once
                    }
                },
        ) {
            val shape = rememberWindowShape()
            // Two panes only once paired: before that the app is one plain chat on every size.
            val twoPanes = state.paired && shape.twoPanes
            androidx.compose.runtime.SideEffect { nav.fitPanes(twoPanes) }
            val rail = state.paired && shape.rail
            // The side menu: always open on the left of a wide window, a drawer from the left elsewhere.
            val permanent = shape.permanentMenu
            val drawer = androidx.compose.material3.rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
            LaunchedEffect(permanent) { if (permanent) drawer.snapTo(androidx.compose.material3.DrawerValue.Closed) }
            val openMenu: () -> Unit = { if (!permanent) scope.launch { drawer.open() } }
            val closeMenu: () -> Unit = {
                nav.menuAskTaken()
                if (drawer.currentValue != androidx.compose.material3.DrawerValue.Closed || drawer.targetValue != androidx.compose.material3.DrawerValue.Closed) scope.launch { drawer.close() }
            }
            // A sheet opened over the menu (a row held) is what Back closes first.
            DrawerBack(drawer, asked = { nav.menuAsked }, sheetUp = { nav.sheet != null }, close = closeMenu)
            // A screen opened from elsewhere (a tapped notification) is not left under an open menu. This
            // stays above the effect below, so it still sees Back's own ask.
            val top = nav.currentEntry.key to nav.detail.lastOrNull()?.key
            val topBefore = remember { arrayOf(top) }
            LaunchedEffect(top) {
                if (topBefore[0] != top && !nav.menuAsked) closeMenu()
                topBefore[0] = top
            }
            // Back from a screen: the menu slides open over Chat (a wide window shows it already).
            LaunchedEffect(nav.menuAsked, permanent) {
                if (nav.menuAsked) try { if (!permanent) drawer.open() } finally { nav.menuAskTaken() }
            }
            // An open side menu has the keyboard put away, and no box takes it back meanwhile.
            val menuUp = nav.menuAsked && !permanent || drawer.currentValue != androidx.compose.material3.DrawerValue.Closed || drawer.targetValue != androidx.compose.material3.DrawerValue.Closed
            val menuKeys = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
            val menuFocus = androidx.compose.ui.platform.LocalFocusManager.current
            androidx.compose.runtime.SideEffect { nav.menuOpen = menuUp }
            LaunchedEffect(menuUp) { if (menuUp) { menuKeys?.hide(); menuFocus.clearFocus() } }
            val ctx = LocalContext.current
            val standalone = LocalStandaloneOk.current
            val given = LocalPhoneEngine.current
            val engine = remember(given, standalone, state.paired) { given ?: if (keepsChatsHere(standalone, state.paired)) Engine.get(ctx) else null }
            val local = engine?.state?.collectAsStateWithLifecycle()?.value
            // A Whisper that ends by any way takes its unsent words with it, whichever screen shows.
            LaunchedEffect(engine) { engine?.state?.map { s -> s.chat.id.takeIf { s.whisper } }?.distinctUntilChanged()?.collect(nav::keepOnlyWhisper) }
            val fold = menuFold
            val menu: @Composable (Modifier) -> Unit = { m -> SideMenu(state, local, station, engine, nav, fold, m, close = closeMenu) }
            val body: @Composable () -> Unit = {
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxSize()
                    .escBack(nav.canGoBack) { nav.back() }
                    .shortcuts(cardAsking = { false }) { cut -> navShortcut(cut, nav, state.paired) },
            ) {
            val panes = shape.panes
            val right = if (twoPanes) rightPane(nav) else null
            Column(
                Modifier.fillMaxHeight()
                    .then(if (right != null && panes != null) Modifier.width(panes.left.dp) else Modifier.weight(1f))
                    .semantics { isTraversalGroup = true; traversalIndex = 1f },
            ) {
                // The home screen of the open section stays built underneath while a page opened from it is on top
                // (opening Settings and coming back doesn't build the chat again); pages slide over it as one stack.
                val shown: @Composable (io.github.odnwks.mimir.nav.Entry, Boolean) -> Unit = { entry, onTop ->
                    // The home screens keep their own saved state (a half-written message) while another one shows.
                    saveable.SaveableStateProvider(if (entry.screen.tabPage && !onTop) "tab-${entry.screen}" else "page-${entry.key}") {
                        // The keyboard pushes up only what sits above it: Chat and a task lift just their
                        // composer (and the dock), so the rest isn't measured again on every frame of
                        // the keyboard's slide; rarer screens with a box lift as a whole.
                        // A page takes every touch on it: nothing of the chat kept built underneath can be pressed
                        // through a gap (owner, 2026-11-28: the chat's mic answered between a task's model and Send).
                        Box(Modifier.fillMaxSize().pointerInput(Unit) { }.background(entry.screen.ground()).windowInsetsPadding(WindowInsets.statusBars).then(if (entry.screen.liftsOwnComposer) Modifier else Modifier.imePadding()).padding(top = entry.screen.clearOfCamera(strip))) {
                            CompositionLocalProvider(LocalTopStrip provides strip.pane(atStart = !permanent, atEnd = right == null)) {
                                Limited(rail || permanent, entry.screen.bottomBar, if (permanent) Limits.Lane else Limits.Reading) { ScreenFor(entry.screen, state, station, nav, chatDraft) }
                            }
                        }
                    }
                }
                // Only the chat is kept (the one home screen that costs a lot to build); the others are swapped as before.
                val layered = nav.stack.first().screen == Screen.Chat
                val covered = layered && nav.stack.size > 1
                val focusNow = androidx.compose.ui.platform.LocalFocusManager.current
                LaunchedEffect(covered) { if (covered) focusNow.clearFocus() }
                Box(Modifier.weight(1f)) {
                    AnimatedContent(
                        targetState = if (layered) nav.stack.first() else nav.currentEntry,
                        modifier = Modifier.fillMaxSize().then(if (covered) Modifier.clearAndSetSemantics { } else Modifier),
                        transitionSpec = { transitionFor(nav.lastMove, reduce) },
                        // The same home screen again (a fresh entry for it) is the same content, not a second copy.
                        contentKey = { if (it.screen.tabPage) "tab-${it.screen}" else it.key },
                        label = "screen",
                    ) { entry -> shown(entry, false) }
                    AnimatedContent(
                        targetState = if (covered) nav.currentEntry else null,
                        modifier = Modifier.fillMaxSize(),
                        transitionSpec = { transitionFor(nav.lastMove, reduce) },
                        contentKey = { it?.key },
                        label = "page",
                    ) { entry -> if (entry != null) shown(entry, true) }
                }
            }
            if (right != null) {
                Spacer(Modifier.width(PaneRules.DIVIDER.dp).fillMaxHeight().background(Palette.Line))
                Box(Modifier.weight(1f).fillMaxHeight().semantics { isTraversalGroup = true; traversalIndex = 2f }) {
                    PaneContent(right, opensFromRight = nav.detailForward) { r ->
                        CompositionLocalProvider(LocalPaneBack provides nav.detail.isNotEmpty(), LocalTopStrip provides strip.pane(atStart = false, atEnd = true)) {
                            val screen = r.entry?.screen
                            if (screen == null) PanePlaceholder(r.placeholder)
                            else saveable.SaveableStateProvider("right-${r.entry.key}") {
                                Box(Modifier.fillMaxSize().background(screen.ground()).windowInsetsPadding(WindowInsets.statusBars).then(if (screen.liftsOwnComposer) Modifier else Modifier.imePadding()).padding(top = screen.clearOfCamera(strip))) {
                                    Limited(true, screen.bottomBar) { ScreenFor(screen, state, station, nav, chatDraft) }
                                }
                            }
                        }
                    }
                }
            }
            }
            }
            // Turning the screen moves the body (and the menu) between a wide row and a drawer: movable content keeps
            // what is composed (the chat, its lists, the open page) instead of building it again on every turn.
            var menuSeen by remember { mutableStateOf(false) }
            val bodyNow by androidx.compose.runtime.rememberUpdatedState(body)
            val menuNow by androidx.compose.runtime.rememberUpdatedState(menu)
            val bodyMoves = remember { androidx.compose.runtime.movableContentOf { bodyNow() } }
            val menuMoves = remember { androidx.compose.runtime.movableContentOf { m: Modifier -> menuNow(m) } }
            CompositionLocalProvider(LocalOpenMenu provides openMenu, LocalPermanentMenu provides permanent, LocalMenuCount provides menuCount(state)) {
                if (permanent) {
                    androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
                        menuMoves(Modifier.width(shape.menuWidth.dp).fillMaxHeight().windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))).semantics { isTraversalGroup = true; traversalIndex = 0f })
                        Spacer(Modifier.width(PaneRules.DIVIDER.dp).fillMaxHeight().background(Palette.Line))
                        Box(Modifier.weight(1f).fillMaxHeight()) { bodyMoves() }
                    }
                } else {
                    androidx.compose.material3.ModalNavigationDrawer(
                        drawerContent = {
                            androidx.compose.material3.ModalDrawerSheet(drawerContainerColor = androidx.compose.ui.graphics.Color(0xFF15181D), modifier = Modifier.width(310.dp)) {
                                // Built when first opened and then kept (off screen while closed), so every later opening costs no
                                // new composition on its first frames; hidden from TalkBack while closed. The state is read inside
                                // the small wrapper below, so opening and closing never recompose the menu itself.
                                if (menuSeen || drawer.currentValue != androidx.compose.material3.DrawerValue.Closed || drawer.targetValue != androidx.compose.material3.DrawerValue.Closed) menuSeen = true
                                if (menuSeen) ClosedMenuQuiet(drawer) { menuMoves(Modifier.fillMaxHeight()) }
                            }
                        },
                        // Opening is the menu button or the swipe from the chat's left edge; once open, a swipe or tap outside closes it.
                        gesturesEnabled = drawer.isOpen,
                        drawerState = drawer,
                    ) { bodyMoves() }
                }
            }
            UndoBar(
                undoable, undoLeft, { undoable?.undo?.invoke(); undoable = null },
                Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars).imePadding().padding(bottom = 72.dp),
            )
            Box(Modifier.imePadding()) { SheetHost(state, station, nav) }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars).padding(start = 12.dp, end = 12.dp, bottom = 132.dp)) { data ->
                Snackbar(containerColor = Palette.Card, contentColor = Palette.Text) { Text(data.visuals.message) }
            }
        }
    }
}

/** Room above a page with no top row of its own, so nothing sits under a camera cut-out. */
private fun Screen.clearOfCamera(strip: TopStrip) =
    if (this == Screen.PairDone) strip.holeBottom else 0.dp

/** Chat and a task lift only their composer above the keyboard. */
private val Screen.liftsOwnComposer: Boolean get() = this == Screen.Chat || this is Screen.Task

private fun Screen.ground() = when (this) {
    Screen.IncognitoTask -> WhisperTint.Ground
    Screen.Notifications -> Palette.NotificationGround
    else -> Palette.Ground
}

/**
 * Whether this phone keeps the chats (its own store): it can run a model, or it is paired (the PC's chats
 * are kept here too). Chat, History and Storage all use this one rule, so they list the same chats (PHW-01).
 */
internal fun keepsChatsHere(standaloneOk: Boolean, paired: Boolean): Boolean = standaloneOk || paired

@Composable
private fun ScreenFor(screen: Screen, state: io.github.odnwks.mimir.data.StationState, station: Station, nav: Navigator, chatDraft: String) {
    when (screen) {
        // An older PC (no "talk") keeps today's paired chat; otherwise one chat, paired or not (Stage 1, 2.1).
        Screen.Chat -> if (state.paired && !state.pcTalks) CompositionLocalProvider(LocalAskTick provides nav.askTick) { ChatScreen(state, station, nav, chatDraft) } else {
            val ctx = LocalContext.current
            val ok = LocalStandaloneOk.current
            val stand = LocalPhoneEngine.current
            val standIn = LocalStandIn.current
            PhoneChat(
                remember(stand, ok, state.paired) { stand ?: if (keepsChatsHere(ok, state.paired)) Engine.get(ctx) else null }, nav, paired = state.paired, pcOnline = state.pc.online, pcName = state.pc.name,
                task = state::task, onMoveTask = { id, p -> station.moveTask(id, p) { m -> android.os.Handler(android.os.Looper.getMainLooper()).post { standIn(m) } } }, menuWaiting = menuCount(state),
                needsYou = state.needsYou.size, unheard = unheardUpdates(state), pcModel = state.models.selectedName, claudeAnswers = state.models.chatsEngine == "paid",
                claudeOffered = state.models.chatsEngine != null, owner = state.owner, onPickEngine = { station.setEngines(it, null) }, choiceKnown = state.models.chatsEngineKnown,
                claudeModel = state.models.chatsModel, claudeChoices = state.models.chatModels, onPickClaudeModel = station::setChatModel,
                station = station,
            )
        }
        Screen.Status -> StatusScreen(state, station, nav)
        Screen.Updates -> UpdatesScreen(state, station, nav)
        Screen.Recent -> RecentActivityScreen(state, station, LocalPhoneEngine.current ?: if (keepsChatsHere(LocalStandaloneOk.current, state.paired)) Engine.get(LocalContext.current) else null, nav)
        Screen.Settings -> SettingsScreen(state, nav)
        Screen.NeedsYou -> NeedsYouScreen(state, station, nav)
        is Screen.Task -> TaskScreen(screen.taskId, state, station, nav)
        is Screen.Change -> ChangeScreen(screen.taskId, state, station, nav)
        is Screen.Project -> ProjectScreen(screen.name, state, station, nav)
        Screen.Models -> {
            val ctx = LocalContext.current
            val ok = LocalStandaloneOk.current
            val stand = LocalPhoneModels.current
            // A phone that can't run a model still sees the list, without the engine.
            val eng = LocalPhoneEngine.current
            val phone = remember(stand, ok, eng) { stand ?: if (ok) (eng ?: Engine.get(ctx)).storeModels(ctx) else null }
            ModelsScreen(state, station, nav, phone)
        }
        is Screen.ModelDetails -> {
            val ctx = LocalContext.current
            val ok = LocalStandaloneOk.current
            val stand = LocalPhoneModels.current
            val eng = LocalPhoneEngine.current
            val phone = remember(stand, ok, eng) { stand ?: if (ok) (eng ?: Engine.get(ctx)).storeModels(ctx) else null }
            ModelDetailsScreen(screen.id, nav, phone)
        }
        Screen.PhonePc -> PhonePcScreen(state, station, nav)
        Screen.PcSettings -> PhonePcScreen(state, station, nav, settings = true)
        Screen.Notifications -> NotificationsScreen(state, station, nav)
        Screen.IncognitoTask -> IncognitoTaskScreen(state, station, nav)
        Screen.Pair -> PairScreen(station, nav, state.screenLock)
        Screen.PairDone -> PairDoneScreen(state, nav)
        Screen.PairError -> PairErrorScreen(state, nav)
        Screen.Chats -> ChatsScreen(state, station, LocalPhoneEngine.current ?: if (keepsChatsHere(LocalStandaloneOk.current, state.paired)) Engine.get(LocalContext.current) else null, nav)
        Screen.Standalone -> StandaloneScreen(LocalPhoneEngine.current ?: Engine.get(LocalContext.current), nav)
        Screen.StandaloneModels -> StandaloneModelsScreen(LocalPhoneEngine.current ?: Engine.get(LocalContext.current), nav)
        is Screen.AllTasks -> AllTasksScreen(state, station, nav, screen.archived)
        Screen.General -> GeneralScreen(state, nav)
        Screen.Storage -> StorageScreen(LocalPhoneEngine.current ?: if (keepsChatsHere(LocalStandaloneOk.current, state.paired)) Engine.get(LocalContext.current) else null, nav, paired = state.paired)
        Screen.Voice -> VoiceScreen(state, station, nav)
        Screen.Voices -> VoicesScreen(nav)
        Screen.About -> AboutScreen(state, nav)
        Screen.Help -> HelpScreen(state, nav)
        Screen.Labs -> LabsScreen(nav)
        is Screen.HelpAnswer -> HelpAnswerScreen(screen.id, state, nav)
        Screen.GroundRules -> GroundRulesScreen(nav)
        Screen.PrivacyCheck -> PrivacyCheckScreen(state, nav)
        is Screen.Browse -> BrowseScreen(screen.url, nav, LocalPhoneEngine.current ?: if (LocalStandaloneOk.current) Engine.get(LocalContext.current) else null)
    }
}

/**
 * The Motion board: a new screen slides in from the side you went while the old one eases back
 * and fades (300 ms); a tapped card grows into its screen from the finger (280 ms).
 * Only position, scale and fade change. With animations removed, screens swap at once.
 */
fun transitionFor(move: Move, reduce: Boolean): ContentTransform {
    if (reduce || move == Move.None) return EnterTransition.None togetherWith ExitTransition.None
    val slide = Motion.spec<androidx.compose.ui.unit.IntOffset>(Motion.SCREEN_MS, false)
    return when (move) {
        Move.Forward, is Move.ToTab -> {
            val fromRight = move == Move.Forward || (move as Move.ToTab).toRight
            val sign = if (fromRight) 1 else -1
            // Slide only, no fade: both screens are solid, and a fade makes the phone's graphics chip
            // draw each whole screen into a second layer on every frame of the move.
            slideInHorizontally(slide) { sign * it } togetherWith slideOutHorizontally(slide) { -sign * it / 4 }
        }
        Move.Back -> ContentTransform(
            slideInHorizontally(slide) { -it / 4 },
            slideOutHorizontally(slide) { it },
            targetContentZIndex = -1f,
        )
        is Move.CardOpen -> {
            val grow = Motion.spec<Float>(Motion.CARD_OPEN_MS, false)
            (scaleIn(grow, initialScale = 0.6f, transformOrigin = TransformOrigin(move.x, move.y)) + fadeIn(grow)) togetherWith
                fadeOut(Motion.spec(Motion.CARD_OPEN_MS, false))
        }
        Move.None -> EnterTransition.None togetherWith ExitTransition.None
    }
}

/** What the right pane shows: what was opened there, or the section's own companion. */
private data class RightPane(val entry: io.github.odnwks.mimir.nav.Entry?, val placeholder: String = "")

/** Null when the left screen has nothing to show beside it (the window keeps one wide pane). */
private fun rightPane(nav: Navigator): RightPane? {
    nav.detail.lastOrNull()?.let { return RightPane(it) }
    return when (nav.current) {
        // Landscape opens on Chat with Needs you beside it.
        Screen.Chat -> RightPane(io.github.odnwks.mimir.nav.Entry(Screen.NeedsYou, -2))
        Screen.Status, is Screen.AllTasks -> RightPane(null, "Pick a task to see it here")
        // Settings opens on its first section, General.
        Screen.Settings -> RightPane(io.github.odnwks.mimir.nav.Entry(Screen.General, -3))
        else -> null
    }
}

/**
 * From 600 dp of width nothing stretches: the screen sits in a 640 dp column in the middle of its pane.
 * Screens that had the bottom bar under them keep clear of the system's bar at the bottom instead.
 */
@Composable
private fun Limited(on: Boolean, clearBottom: Boolean, max: androidx.compose.ui.unit.Dp = Limits.Reading, content: @Composable () -> Unit) {
    if (!on) { content(); return }
    Centered(max, if (clearBottom) Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)) else Modifier) { content() }
}

/**
 * Actions a keyboard shortcut can trigger; injectable for unit tests (PHU-15).
 */
interface ShortcutActions {
    fun goToChat()
    fun goToStatus()
    fun goToUpdates()
    fun goToSettings()
    fun askClaude()
    fun search()
    fun nextNeedsYou()
    fun allowCard()
    fun dontAllowCard()
    fun pauseClaude()
    fun openTalk()
    fun showKeyList()
    fun sendMessage()
}

/** Routes a [Shortcut] to the appropriate action (PHU-15). Returns true when handled. */
fun handleShortcut(cut: Shortcut, actions: ShortcutActions, paired: Boolean, cardAsking: Boolean): Boolean {
    // Before pairing, only tab navigation and Settings.
    if (!paired && cut !in setOf(Shortcut.Chat, Shortcut.Status, Shortcut.Updates, Shortcut.Settings, Shortcut.Keys)) return false
    when (cut) {
        Shortcut.Chat -> actions.goToChat()
        Shortcut.Status -> actions.goToStatus()
        Shortcut.Updates -> actions.goToUpdates()
        Shortcut.Settings -> actions.goToSettings()
        Shortcut.AskClaude, Shortcut.MessageBox -> actions.askClaude()
        Shortcut.Search -> actions.search()
        Shortcut.NextNeedsYou -> actions.nextNeedsYou()
        Shortcut.Allow -> if (cardAsking) actions.allowCard() else return false
        Shortcut.DontAllow -> if (cardAsking) actions.dontAllowCard() else return false
        Shortcut.Pause -> actions.pauseClaude()
        Shortcut.Talk -> actions.openTalk()
        Shortcut.Keys -> actions.showKeyList()
        Shortcut.Send -> actions.sendMessage()
        else -> return false
    }
    return true
}

/** The keyboard shortcuts that move around the app (Section 7 of the tablet redesign). */
private fun navShortcut(cut: Shortcut, nav: Navigator, paired: Boolean): Boolean {
    // Before pairing, the tabs and Settings; the rest needs the PC.
    if (!paired && cut !in setOf(Shortcut.Chat, Shortcut.Status, Shortcut.Updates, Shortcut.Settings)) return false
    when (cut) {
        Shortcut.Chat -> nav.selectTab(Tab.Chat)
        Shortcut.Status -> nav.selectTab(Tab.Status)
        Shortcut.Updates -> nav.selectTab(Tab.Updates)
        Shortcut.Settings -> nav.open(Screen.Settings)
        Shortcut.AskClaude, Shortcut.MessageBox -> nav.ask()
        Shortcut.Search -> nav.open(Screen.AllTasks())
        Shortcut.NextNeedsYou -> nav.open(Screen.NeedsYou)
        else -> return false
    }
    return true
}

/** Back closes an open or opening menu. The drawer's state is read here, so a change recomposes only this. */
@Composable
private fun DrawerBack(drawer: androidx.compose.material3.DrawerState, asked: () -> Boolean, sheetUp: () -> Boolean, close: () -> Unit) {
    val up = asked() || drawer.currentValue != androidx.compose.material3.DrawerValue.Closed || drawer.targetValue != androidx.compose.material3.DrawerValue.Closed
    BackHandler(enabled = up && !sheetUp()) { close() }
}

/** The kept menu is invisible to TalkBack and tests while shut. The drawer's state is read here, not in the menu. */
@Composable
private fun ClosedMenuQuiet(drawer: androidx.compose.material3.DrawerState, content: @Composable () -> Unit) {
    val shut = drawer.currentValue == androidx.compose.material3.DrawerValue.Closed && drawer.targetValue == androidx.compose.material3.DrawerValue.Closed
    Box(Modifier.fillMaxSize().then(if (shut) Modifier.clearAndSetSemantics { } else Modifier)) { content() }
}
