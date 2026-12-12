package app.tsukaima.ui.shell

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tsukaima.data.ServerChanges
import app.tsukaima.data.prefs.Settings
import app.tsukaima.data.ticks
import app.tsukaima.di.AppContainer
import app.tsukaima.ui.components.ToastHost
import app.tsukaima.share.ShareTarget
import android.util.Log
import java.io.IOException
import app.tsukaima.ui.drawer.DrawerViewModel
import app.tsukaima.ui.drawer.SessionsDrawer
import app.tsukaima.ui.navigation.Route
import app.tsukaima.ui.navigation.TsukaimaNavHost
import app.tsukaima.ui.navigation.navigateTop
import app.tsukaima.ui.theme.Dimens
import app.tsukaima.ui.theme.windowWidth
import app.tsukaima.ui.theme.Motion
import app.tsukaima.ui.theme.tsukaima
import app.tsukaima.notifications.ApprovalNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

/**
 * The frame every screen lives in (HANDOFF §4, §8).
 *
 * - Until settings have loaded, only the page background (no NavHost), so the app never starts at Onboarding
 *   and then jumps. The start destination is decided once, from the first loaded settings.
 * - Phone (< 720dp): a [ModalNavigationDrawer] with the 296dp [SessionsDrawer], `scrim` token, 200 ms slide.
 * - Wide (≥ 720dp): a persistent 300dp drawer pane, hairline, and the screen centred at most 760dp wide. No pane
 *   on Onboarding.
 * - An auth failure routes to Settings with a toast. Hosts the app's [ToastHost].
 */
@Composable
fun AppShell(container: AppContainer) {
    val vm: AppViewModel = viewModel(factory = viewModelFactory { initializer { AppViewModel(container) } })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val colors = MaterialTheme.tsukaima

    Box(
        Modifier
            .fillMaxSize()
            .background(colors.surfacePage),
    ) {
        settings?.let { loaded -> LoadedShell(container, vm, loaded) }
        ToastHost(
            container.toastState,
            Modifier
                .align(Alignment.BottomCenter)
                // Capped like the rest of the wide layout: a long toast wraps rather than spanning the whole window
                // (and the drawer pane beside the content).
                .widthIn(max = 480.dp)
                // The IME too: with edge-to-edge the keyboard is only an inset, so a toast raised while typing
                // would otherwise sit under it. Without a keyboard this is just the navigation bar.
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(start = 16.dp, end = 16.dp, bottom = 84.dp),
        )
    }
}

@Composable
private fun LoadedShell(container: AppContainer, vm: AppViewModel, firstSettings: Settings) {
    val colors = MaterialTheme.tsukaima
    // Decided once from the first loaded settings; saveable so a recreated activity keeps the restored graph.
    val startRoute = rememberSaveable { if (firstSettings.onboarded) Route.Status.path else Route.Onboarding.path }
    val navController = rememberNavController()
    val drawerVm: DrawerViewModel = viewModel(
        factory = viewModelFactory {
            initializer {
                DrawerViewModel(
                    container.repository,
                    container.settings,
                    isReachable = { container.connection.hermes.value.reachable },
                    changes = container.gateway.events.ticks(ServerChanges.SESSIONS),
                    store = container.chatStore,
                    onDeleted = { id ->
                        container.chatStore.forget(id)
                        if (container.settings.value?.lastChatId == id) {
                            try {
                                container.settingsStore.update { it.copy(lastChatId = null) }
                            } catch (e: IOException) {
                                Log.w("Tsukaima", "forgetting the last chat failed", e)
                            }
                        }
                    },
                )
            }
        },
    )
    val drawerState by drawerVm.state.collectAsStateWithLifecycle()
    val drawerOpen by vm.drawerOpen.collectAsStateWithLifecycle()
    val wide = windowWidth() >= Dimens.wideBreakpoint

    val entry by navController.currentBackStackEntryAsState()
    val currentRoute = entry?.destination?.route
    // A new chat's route has no session; the one it bound since is on its entry (written by the NavHost).
    val bound by remember(entry) {
        entry?.takeIf { it.destination.route == Route.Chat.path }?.savedStateHandle?.getStateFlow<String?>(Route.KEY_BOUND_SESSION, null)
            ?: MutableStateFlow<String?>(null)
    }.collectAsStateWithLifecycle()
    val selectedSession = chatShowing(currentRoute, entry?.arguments?.getString(Route.ARG_SESSION), bound)
    val onboarding = currentRoute == null || currentRoute == Route.Onboarding.path

    LaunchedEffect(selectedSession) { drawerVm.select(selectedSession) }
    LaunchedEffect(wide) { if (wide) vm.closeDrawer() } // the pane replaces the overlay; don't reopen it later
    // Phone: reload when the overlay opens. Wide: the pane is always visible, so reload on each screen change
    // (a chat created or archived elsewhere shows up when the user moves on).
    LaunchedEffect(drawerOpen) { if (drawerOpen) drawerVm.refresh() }
    // Live refresh (`sessions.changed`) only while the drawer is on screen and the app is resumed.
    LifecycleResumeEffect(drawerOpen, wide, onboarding) {
        drawerVm.setVisible((drawerOpen || wide) && !onboarding)
        onPauseOrDispose { drawerVm.setVisible(false) }
    }
    LaunchedEffect(wide, entry?.id) { if (wide && entry != null) drawerVm.refresh() }
    LaunchedEffect(drawerVm) { drawerVm.errors.collect { container.toastState.show(it) } }
    LaunchedEffect(drawerVm, navController) {
        // The open chat was deleted or archived from the drawer: don't leave it on a dead id.
        drawerVm.openSessionRemoved.collect { id ->
            if (navController.currentBackStackEntry.showsChat(id)) navController.navigateTop(Route.Chat.create())
        }
    }
    LaunchedEffect(navController) {
        // A notification asked for a screen: chat opens the session that asked (else the last conversation),
        // settings the pairing list.
        container.openScreen.filterNotNull().collect { request ->
            container.openScreen.value = null
            if (navController.currentBackStackEntry?.destination?.route == Route.Onboarding.path) {
                // Not set up yet: no chat can take a share, so it goes (with its cached copies).
                container.pendingShare.getAndUpdate { null }?.let { dropped ->
                    container.appScope.launch(Dispatchers.IO) { dropped.files.forEach(container.sharedFiles::delete) }
                }
                return@collect
            }
            when (request.screen) {
                ApprovalNotifier.SCREEN_CHAT -> {
                    // A share for a new chat opens one (not the last conversation): the new chat takes it.
                    val newChatShare = container.pendingShare.value?.target == ShareTarget.NewChat
                    // A notification's own session id still wins.
                    val session = request.sessionId
                        ?: if (newChatShare) null else container.settings.value?.lastSessionId
                    // Already on screen (a new chat that has bound this session counts): leave it, live voice and all.
                    if (!navController.currentBackStackEntry.showsChat(session)) navController.navigateTop(Route.Chat.create(session))
                }
                ApprovalNotifier.SCREEN_SETTINGS -> navController.navigate(Route.Settings.path) { launchSingleTop = true }
                ApprovalNotifier.SCREEN_NEW_CHAT -> navController.navigateTop(Route.Chat.create())
                ApprovalNotifier.SCREEN_VOICE -> navController.navigateTop(Route.Chat.create(voice = true))
            }
        }
    }
    LaunchedEffect(vm, navController) {
        vm.authPrompts.collect {
            navController.navigate(Route.Settings.path) { launchSingleTop = true }
            container.toastState.show("Sign in again to reconnect")
        }
    }

    val go: (String) -> Unit = { route ->
        vm.closeDrawer()
        navController.navigateTop(route)
    }
    val drawer: @Composable (Dp) -> Unit = { width ->
        Row(Modifier.fillMaxHeight()) {
            SessionsDrawer(
                state = drawerState,
                onNewChat = { go(Route.Chat.create()) },
                onStatus = { go(Route.Status.path) },
                onCron = { go(Route.Cron.path) },
                onOpen = { id ->
                    if (id == selectedSession) vm.closeDrawer() else go(Route.Chat.create(id))
                },
                onRename = drawerVm::rename,
                onArchive = drawerVm::archive,
                onPin = drawerVm::pin,
                onLoadMore = drawerVm::loadMore,
                onDelete = drawerVm::delete,
                onSettings = { go(Route.Settings.path) },
                onQuery = drawerVm::setQuery,
                onShowArchived = drawerVm::setShowArchived,
            onShowCron = drawerVm::setShowCron,
                modifier = Modifier.width(width),
            )
            VerticalDivider(thickness = 1.dp, color = colors.hairline)
        }
    }
    val screens: @Composable (Modifier) -> Unit = { modifier ->
        // With the pane shown, the content is not at the start edge: the pane takes that inset, so padding it
        // here too would leave an empty band beside the hairline (landscape nav bar or cutout on the left).
        val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        TsukaimaNavHost(
            container = container,
            navController = navController,
            startRoute = startRoute,
            showMenu = !wide,
            onMenu = vm::openDrawer,
            modifier = modifier.windowInsetsPadding(
                if (wide && !onboarding) insets.only(WindowInsetsSides.Vertical + WindowInsetsSides.End) else insets,
            ),
        )
    }

    // One composition tree for both layouts: the NavHost keeps the same position (hence the same saveable
    // keys) whether the window is wide or not, so a fold/unfold recreate restores every screen's saved state.
    // Wide just disables the overlay and shows the pane beside the content.
    ShellDrawer(
        open = drawerOpen && !wide,
        enabled = !wide && !onboarding,
        onOpenChange = { if (it) vm.openDrawer() else vm.closeDrawer() },
        drawer = { if (!wide) drawer(Dimens.drawerWidth) },
    ) {
        Row(Modifier.fillMaxSize()) {
            if (wide && !onboarding) drawer(Dimens.paneWidth)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentAlignment = Alignment.TopCenter,
            ) {
                screens(
                    Modifier
                        .then(if (wide) Modifier.widthIn(max = Dimens.contentMax) else Modifier)
                        .fillMaxWidth()
                        .fillMaxHeight(),
                )
            }
        }
    }
}

/**
 * The stored session a back-stack entry shows, when it is a chat: the one it has bound since it opened ([bound],
 * [Route.KEY_BOUND_SESSION]), else the one its route names ([routeSession]). A chat opened as new keeps a null route
 * session for its whole life, so comparing against the route alone took the open conversation for another one, and
 * navigating there replaced the entry (ending its live voice, dropping its draft). Null for other screens.
 */
internal fun chatShowing(route: String?, routeSession: String?, bound: String?): String? =
    if (route == Route.Chat.path) bound ?: routeSession else null

/** Whether [session] is the conversation already on screen in [chatShowing]'s terms; a null session never is. */
internal fun alreadyOpen(session: String?, route: String?, routeSession: String?, bound: String?): Boolean =
    session != null && chatShowing(route, routeSession, bound) == session

private fun NavBackStackEntry?.showsChat(session: String?): Boolean = this != null && alreadyOpen(
    session, destination.route, arguments?.getString(Route.ARG_SESSION),
    if (destination.route == Route.Chat.path) savedStateHandle.get<String>(Route.KEY_BOUND_SESSION) else null,
)

/**
 * [ModalNavigationDrawer] driven by [open], reporting user dismissals (scrim tap, swipe, back) through
 * [onOpenChange]. Gestures are off when not [enabled] (unless it is open, so it can still be swiped shut).
 * Used in both layouts so [content] never moves in the tree; on wide it stays closed with an empty sheet.
 */
@Composable
private fun ShellDrawer(
    open: Boolean,
    enabled: Boolean,
    onOpenChange: (Boolean) -> Unit,
    drawer: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val state = rememberDrawerState(DrawerValue.Closed)
    val slide = remember { tween<Float>(Motion.base, easing = Motion.easing) }
    LaunchedEffect(open) {
        // HANDOFF §4: slide 200 ms on the quiet curve. Material 1.4 takes open()/close() timing from its
        // MotionScheme, which is internal there, so the explicit-spec animateTo is the only way to set it.
        @Suppress("DEPRECATION")
        state.animateTo(if (open) DrawerValue.Open else DrawerValue.Closed, slide)
    }
    LaunchedEffect(state) {
        snapshotFlow { state.currentValue }.collect { onOpenChange(it == DrawerValue.Open) }
    }
    ModalNavigationDrawer(
        drawerContent = {
            ModalDrawerSheet(
                drawerState = state,
                drawerShape = RoundedCornerShape(0.dp),
                drawerContainerColor = MaterialTheme.tsukaima.surfaceRaised,
                drawerTonalElevation = 0.dp,
                windowInsets = WindowInsets(0),
                modifier = Modifier.width(Dimens.drawerWidth + 1.dp), // + the 1dp hairline
            ) { drawer() }
        },
        drawerState = state,
        gesturesEnabled = enabled || state.isOpen,
        scrimColor = MaterialTheme.tsukaima.scrim,
        content = content,
    )
}
