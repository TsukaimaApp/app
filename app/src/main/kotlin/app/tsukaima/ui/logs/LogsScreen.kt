package app.tsukaima.ui.logs

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import app.tsukaima.ui.chat.components.CodeBlock
import app.tsukaima.ui.components.Chip
import app.tsukaima.ui.components.IconButton44
import app.tsukaima.ui.components.IconName
import app.tsukaima.ui.theme.TsukaimaTheme
import app.tsukaima.ui.theme.TsukaimaType
import app.tsukaima.ui.theme.tsukaima

private const val REFRESH_MS = 5_000L

/** About one log line: closer than this to the bottom still counts as following the tail. */
private val FOLLOW_SLACK = 24.dp

/**
 * What the log pane says in place of the lines (D8, r1-states-12), or null when it shows the lines, or nothing when a
 * fetch failed with no lines (the error caption above already says why). [answered] is whether a fetch for the shown
 * file and level has come back yet: until then an empty pane is 'Loading…'. After it, an empty pane is 'No log lines
 * yet.' even while the 5 s poll runs, so a quiet log does not blink back to 'Loading…' at every poll.
 */
internal fun logsPlaceholder(state: LogsUiState, answered: Boolean): String? = when {
    state.lines.isNotEmpty() || state.error != null -> null
    state.loading && !answered -> "Loading…"
    else -> "No log lines yet."
}

/** Read-only log tail. Auto-refreshes every 5 s while the screen is resumed. */
@Composable
fun LogsScreen(vm: LogsViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(REFRESH_MS)
                vm.refresh()
            }
        }
    }
    LogsContent(state, onBack, vm::setFile, vm::setLevel)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LogsContent(
    state: LogsUiState,
    onBack: () -> Unit = {},
    onFile: (String) -> Unit = {},
    onLevel: (String?) -> Unit = {},
) {
    val colors = MaterialTheme.tsukaima
    val scroll = rememberScrollState()
    val text = state.text
    // Follow the tail only while the reader is at it (within about a line of the bottom), so a refresh never
    // yanks someone reading older lines; a new file or level starts at the bottom again.
    val slack = with(LocalDensity.current) { FOLLOW_SLACK.roundToPx() }
    var pinned by remember { mutableStateOf(true) }
    var shownFilter by remember { mutableStateOf(state.file to state.level) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) pinned = scroll.value >= scroll.maxValue - slack
        }
    }
    LaunchedEffect(text) {
        withFrameNanos { }
        val filter = state.file to state.level
        if (pinned || filter != shownFilter) {
            shownFilter = filter
            scroll.scrollTo(scroll.maxValue)
            pinned = true
        }
    }
    // A new file or level starts unanswered: the VM sets `loading` in the same update that changes the filter.
    var answered by remember(state.file, state.level) { mutableStateOf(false) }
    SideEffect { if (!state.loading) answered = true }
    val placeholder = logsPlaceholder(state, answered)

    Column(Modifier.fillMaxSize().background(colors.surfacePage)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // D4 (r2-a11y-r2-08): 44dp to look at, Android's 48dp to touch.
            IconButton44(IconName.ArrowBack, "Back", onBack, Modifier.minimumInteractiveComponentSize())
            Text("Logs", style = TsukaimaType.title, color = colors.ink1, modifier = Modifier.semantics { heading() })
        }
        // Wraps on a narrow screen or a large font instead of clipping the level chips.
        FlowRow(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("gateway", "agent").forEach { f ->
                Chip(
                    "$f.log",
                    onClick = { onFile(f) },
                    modifier = Modifier.minimumInteractiveComponentSize(),
                    selected = state.file == f,
                )
            }
            Box(Modifier.width(1.dp).height(24.dp).background(colors.hairline))
            Chip(
                "All",
                onClick = { onLevel(null) },
                modifier = Modifier.minimumInteractiveComponentSize(),
                selected = state.level == null,
            )
            Chip(
                "Warn+",
                onClick = { onLevel(LEVEL_WARN) },
                modifier = Modifier.minimumInteractiveComponentSize(),
                selected = state.level == LEVEL_WARN,
            )
        }
        if (state.error != null) {
            Text(
                state.error,
                style = TsukaimaType.caption,
                color = colors.ink3,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 2.dp),
            )
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 20.dp)
                .verticalScroll(scroll),
        ) {
            if (placeholder != null) {
                Text(placeholder, style = TsukaimaType.caption, color = colors.ink3)
            } else {
                CodeBlock(code = text, lang = "${state.file}.log · last $LOG_LINES", readOnly = true)
            }
        }
    }
}

private val sample = listOf(
    "2026-10-20 14:02:11,001 INFO gateway.run: telegram poll ok (3 updates)\n",
    "2026-10-20 14:02:15,420 WARNING storage: token expires in 2 days\n",
    "2026-10-20 14:03:01,877 INFO cron: inbox-triage fired\n",
)

@Composable
private fun LogsPreview(dark: Boolean) {
    TsukaimaTheme(darkTheme = dark) {
        LogsContent(LogsUiState(lines = sample, error = "Couldn't load logs: HTTP 502"))
    }
}

@Preview(name = "Logs light", showBackground = true)
@Composable
private fun LogsLightPreview() = LogsPreview(dark = false)

@Preview(name = "Logs dark", showBackground = true)
@Composable
private fun LogsDarkPreview() = LogsPreview(dark = true)
