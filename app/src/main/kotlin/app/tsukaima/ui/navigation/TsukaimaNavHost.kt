package app.tsukaima.ui.navigation

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.ui.Modifier
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import app.tsukaima.BuildConfig
import app.tsukaima.data.ServerChanges
import app.tsukaima.data.ticks
import app.tsukaima.di.AppContainer
import app.tsukaima.diagnostics.Diagnostics
import app.tsukaima.ui.chat.ChatScreen
import app.tsukaima.ui.chat.ChatViewModel
import app.tsukaima.ui.chat.ContainerChatBackend
import app.tsukaima.ui.cron.CronEditScreen
import app.tsukaima.ui.cron.CronScreen
import app.tsukaima.ui.cron.CronViewModel
import app.tsukaima.ui.cron.HermesCronSource
import app.tsukaima.ui.logs.HermesLogsSource
import app.tsukaima.ui.logs.LogsScreen
import app.tsukaima.ui.logs.LogsViewModel
import app.tsukaima.ui.onboarding.OnboardingScreen
import app.tsukaima.ui.settings.SettingsScreen
import app.tsukaima.ui.settings.SettingsViewModel
import app.tsukaima.ui.status.HermesStatusSource
import app.tsukaima.ui.status.StatusScreen
import app.tsukaima.ui.status.StatusViewModel
import app.tsukaima.ui.theme.Motion
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/**
 * Every [Route], cross-fading 220 ms between screens. [showMenu] is false on the wide layout, where the drawer is
 * a persistent pane.
 */
@Composable
fun TsukaimaNavHost(
    container: AppContainer,
    navController: NavHostController,
    startRoute: String,
    showMenu: Boolean,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fade = tween<Float>(Motion.screen, easing = Motion.easing)
    val back: () -> Unit = { navController.popBackStack() }
    NavHost(
        navController = navController,
        startDestination = startRoute,
        modifier = modifier,
        enterTransition = { fadeIn(fade) },
        exitTransition = { fadeOut(fade) },
        popEnterTransition = { fadeIn(fade) },
        popExitTransition = { fadeOut(fade) },
    ) {
        composable(Route.Onboarding.path) {
            // Single-top: a double tap must not stack two Settings screens (Back would land on the second).
            OnboardingScreen(onConnect = { navController.navigate(Route.Settings.path) { launchSingleTop = true } })
        }
        composable(Route.Status.path) {
            val vm: StatusViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        StatusViewModel(
                            HermesStatusSource(
                                container.repository,
                                container.connection,
                                // A new pairing request moves nothing platforms.changed watches; it has its own event.
                                container.gateway.events.ticks(ServerChanges.PLATFORMS, ServerChanges.PAIRING),
                                configuredUrl = { container.settings.value?.serverUrl.orEmpty() },
                                cached = { container.chatStore.sessions() },
                            ),
                            toast = container.toastState::show,
                        )
                    }
                },
            )
            StatusScreen(
                vm = vm,
                onMenu = onMenu,
                showMenu = showMenu,
                onSettings = { navController.navigate(Route.Settings.path) { launchSingleTop = true } },
                onNewChat = { navController.navigateTop(Route.Chat.create()) },
                onCron = { navController.navigateTop(Route.Cron.path) },
                onContinue = { navController.navigateTop(Route.Chat.create(it)) },
                onOpenCached = { navController.navigateTop(Route.Chat.create(it)) },
            )
        }
        composable(
            Route.Chat.path,
            arguments = listOf(
                navArgument(Route.ARG_SESSION) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument(Route.ARG_VOICE) {
                    type = NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { entry ->
            val session = entry.arguments?.getString(Route.ARG_SESSION)
            // Keyed by the session too, so a VM is never reused for a different chat. The key stays the route's
            // session (a rotation must find the same VM); a VM built afresh for this entry (after process death)
            // resumes the session the chat bound, so a new chat comes back as itself rather than as another new one.
            val vm: ChatViewModel = viewModel(
                key = "chat-$session",
                factory = viewModelFactory {
                    initializer {
                        ChatViewModel(ContainerChatBackend(container), entry.savedStateHandle.get<String>(Route.KEY_BOUND_SESSION) ?: session)
                    }
                },
            )
            LaunchedEffect(vm, entry) {
                // Which conversation this entry shows, for the shell (notification taps, drawer) and for process death.
                vm.state.map { it.chat.storedSessionId }.filterNotNull().distinctUntilChanged()
                    .collect { entry.savedStateHandle[Route.KEY_BOUND_SESSION] = it }
            }
            val settings by container.settings.collectAsStateWithLifecycle()
            val locked by container.appLock.locked.collectAsStateWithLifecycle()
            ChatScreen(
                vm = vm,
                onMenu = onMenu,
                showMenu = showMenu,
                onStatus = { navController.navigateTop(Route.Status.path) },
                onDeleted = { navController.navigateTop(Route.Chat.create()) },
                visibleSession = container.visibleLiveSessionId,
                onOpenSession = { navController.navigateTop(Route.Chat.create(it)) },
                startVoice = startVoiceNow(
                    requested = entry.arguments?.getBoolean(Route.ARG_VOICE) == true,
                    lockOn = settings?.appLock == true,
                    locked = locked,
                ),
                devices = container.devices,
                refused = container.gateway.refused,
            )
        }
        composable(Route.Cron.path) {
            CronScreen(
                vm = cronViewModel(container),
                onBack = back,
                onEdit = { navController.navigate(Route.CronEdit.create(it?.id)) },
            )
        }
        composable(
            Route.CronEdit.path,
            arguments = listOf(
                navArgument(Route.ARG_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { entry ->
            // Shares the list's ViewModel (the open draft lives there); falls back to its own, which closes at once.
            val owner = remember(entry) { runCatching { navController.getBackStackEntry(Route.Cron.path) }.getOrDefault(entry) }
            CronEditScreen(vm = cronViewModel(container, owner), onClose = back)
        }
        composable(Route.Settings.path) {
            val context = LocalContext.current
            val appContext = context.applicationContext
            val vm: SettingsViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        SettingsViewModel(
                            container.repository, container.settingsStore, container.credentials, container.connection,
                            onSignedOut = container::signedOut,
                            toast = container.toastState::show,
                            voiceLanguages = { includeEngine -> container.voiceLanguages(includeEngine) },
                            buildReport = {
                                Diagnostics.buildReport(
                                    appContext, container.settings.value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                                )
                            },
                            saveReport = { name, text -> container.fileSaver.save(name, "text/plain", okio.Buffer().writeUtf8(text)) },
                            devices = container.devices,
                            lastCrash = { Diagnostics.lastCrash(appContext) },
                            clearCrash = { Diagnostics.clearCrash(appContext) },
                        )
                    }
                },
            )
            LaunchedEffect(vm) {
                // First run: sign-in finished from Onboarding, so Settings is the only screen; go home.
                vm.signedIn.collect {
                    val hasStatus = runCatching { navController.getBackStackEntry(Route.Status.path) }.isSuccess
                    if (!hasStatus) navController.navigateTop(Route.Status.path)
                }
            }
            LaunchedEffect(vm) {
                // Signed out: back to first run, with nothing (chats, status) left on the back stack.
                vm.signedOut.collect {
                    navController.navigate(Route.Onboarding.path) {
                        popUpTo(navController.graph.id) { inclusive = true }
                    }
                }
            }
            SettingsScreen(
                vm = vm,
                onBack = back,
                onLogs = { navController.navigate(Route.Logs.path) },
                onOpenDashboard = {
                    val url = container.settings.value?.serverUrl.orEmpty()
                    if (url.isEmpty()) {
                        container.toastState.show("Sign in first")
                    } else {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                        } catch (_: ActivityNotFoundException) {
                            container.toastState.show("No browser to open $url")
                        }
                    }
                },
            )
        }
        composable(Route.Logs.path) {
            val vm: LogsViewModel = viewModel(
                factory = viewModelFactory { initializer { LogsViewModel(HermesLogsSource(container.repository)) } },
            )
            LogsScreen(vm = vm, onBack = back)
        }
    }
}

/**
 * Whether a chat opened for voice (the widget's mic, the Voice shortcut) may start it now. Not while the app lock
 * covers the app: the shell stays composed under the lock screen, so the mic would listen and the agent answer
 * aloud before the user proved who they are. Voice starts once they unlock.
 */
internal fun startVoiceNow(requested: Boolean, lockOn: Boolean, locked: Boolean): Boolean = requested && !(lockOn && locked)

@Composable
private fun cronViewModel(container: AppContainer, owner: ViewModelStoreOwner? = null): CronViewModel {
    val factory = viewModelFactory {
        initializer {
            CronViewModel(HermesCronSource(container.repository), container.gateway.events.ticks(ServerChanges.CRON)) {
                container.toastState.show(it)
            }
        }
    }
    return if (owner == null) viewModel(factory = factory) else viewModel(owner, factory = factory)
}

/**
 * Navigates to a drawer destination. Status is home: the target replaces everything above Status (a chat
 * replaces the previous chat with a new back-stack entry), so Back from any drawer destination returns to Status. When Status is not on
 * the back stack (first run, or after a sign-out, started at Onboarding), the stack is rebuilt as Status → [route].
 */
fun NavController.navigateTop(route: String) {
    val hasStatus = runCatching { getBackStackEntry(Route.Status.path) }.isSuccess
    if (!hasStatus) {
        navigate(Route.Status.path) {
            // The whole stack: the start destination may not be on it (after a sign-out it is Onboarding → Settings).
            popUpTo(graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }
    if (route == Route.Status.path) {
        if (hasStatus) popBackStack(Route.Status.path, inclusive = false)
        return
    }
    navigate(route) {
        popUpTo(Route.Status.path)
        // A chat always gets a fresh entry (and so a fresh ChatViewModel): single-top would hand chat X's
        // entry the arguments of chat Y. popUpTo already keeps chats from stacking.
        launchSingleTop = route != Route.Chat.create() && !route.startsWith(Route.Chat.create() + "?")
    }
}
