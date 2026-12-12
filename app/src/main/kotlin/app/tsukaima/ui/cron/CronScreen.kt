package app.tsukaima.ui.cron

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.JsonPrimitive
import app.tsukaima.data.api.CronJobDto
import app.tsukaima.data.api.CronScheduleDto
import app.tsukaima.domain.cron.CronHuman
import app.tsukaima.ui.components.ButtonSize
import app.tsukaima.ui.components.ConfirmDialog
import app.tsukaima.ui.components.IconButton44
import app.tsukaima.ui.components.IconName
import app.tsukaima.ui.components.MenuItem
import app.tsukaima.ui.components.MenuSheet
import app.tsukaima.ui.components.SecondaryButton
import app.tsukaima.ui.components.SkeletonBlock
import app.tsukaima.ui.components.TsukaimaRow
import app.tsukaima.ui.theme.TsukaimaTheme
import app.tsukaima.ui.theme.TsukaimaType
import app.tsukaima.ui.theme.tsukaima
import java.time.Instant

/**
 * Cron job list. [onEdit] receives a job to edit, or null for a new one; the caller navigates to the editor.
 *
 * A paused job keeps full contrast (D3: dimming it fell under AA) and says "Paused" in ink2 where the next run
 * would be. The 44dp buttons take 48dp of room ([minimumInteractiveComponentSize], D4): Android's touch minimum,
 * same look.
 */
@Composable
fun CronScreen(vm: CronViewModel, onBack: () -> Unit, onEdit: (CronJobDto?) -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    CronContent(
        state = state,
        onBack = onBack,
        onNew = { vm.startEdit(null); onEdit(null) },
        onRun = vm::runNow,
        onPause = vm::pause,
        onResume = vm::resume,
        onEdit = { vm.startEdit(it); onEdit(it) },
        onDelete = vm::delete,
        onRetry = vm::refresh,
    )
}

@Composable
internal fun CronContent(
    state: CronUiState,
    onBack: () -> Unit = {},
    onNew: () -> Unit = {},
    onRun: (String) -> Unit = {},
    onPause: (String) -> Unit = {},
    onResume: (String) -> Unit = {},
    onEdit: (CronJobDto) -> Unit = {},
    onDelete: (String) -> Unit = {},
    onRetry: () -> Unit = {},
) {
    val colors = MaterialTheme.tsukaima
    // Ids, not DTOs, so the menu and the Delete confirmation survive rotation and fold/unfold; they are resolved
    // against the current list, and a job gone after a refresh simply closes them.
    var menuId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val now = remember(state.jobs) { Instant.now() }

    Column(Modifier.fillMaxSize().background(colors.surfacePage)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton44(IconName.ArrowBack, "Back", onBack, Modifier.minimumInteractiveComponentSize())
            Text("Cron", style = TsukaimaType.title, color = colors.ink1, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.weight(1f))
            SecondaryButton("New job", onNew, Modifier.minimumInteractiveComponentSize(), icon = IconName.Add, size = ButtonSize.Sm)
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            state.jobs.forEach { job ->
                val paused = job.isPaused
                TsukaimaRow(
                    title = job.title,
                    subtitle = CronHuman.subtitle(job.expr),
                    leading = if (paused) IconName.PauseCircle else IconName.Schedule,
                    trailing = {
                        if (paused) {
                            Text("Paused", style = TsukaimaType.caption, color = colors.ink2)
                        } else {
                            val meta = CronHuman.nextRunLabel(job.nextRunAt, now)
                            if (meta.isNotEmpty()) Text(meta, style = TsukaimaType.caption, color = colors.ink3)
                        }
                    },
                    onClick = { menuId = job.id },
                    onLongClick = { menuId = job.id },
                )
            }
            if (state.jobs.isEmpty() && state.loadFailed) {
                // A failed first load is not an empty list; the error stays up while a retry runs.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Couldn’t load jobs.", style = TsukaimaType.caption, color = colors.ink3, modifier = Modifier.weight(1f))
                    SecondaryButton(
                        if (state.loading) "Retrying…" else "Retry",
                        onRetry,
                        Modifier.minimumInteractiveComponentSize(),
                        icon = IconName.Refresh,
                        size = ButtonSize.Sm,
                        enabled = !state.loading,
                    )
                }
            } else if (state.jobs.isEmpty() && state.loading) {
                // First load still running: placeholder rows, so it does not read as an empty list.
                SkeletonBlock(Modifier.padding(horizontal = 12.dp).fillMaxWidth(0.7f).height(14.dp))
                SkeletonBlock(Modifier.padding(horizontal = 12.dp).fillMaxWidth(0.5f).height(14.dp))
            } else if (state.jobs.isEmpty() && !state.loading) {
                Text(
                    "No cron jobs yet. Tap New job to add one.",
                    style = TsukaimaType.caption,
                    color = colors.ink3,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            Text(
                "Jobs run on the Hermes host in its local time.",
                style = TsukaimaType.caption,
                color = colors.ink3,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp),
            )
        }
    }

    val picked = state.jobs.firstOrNull { it.id == menuId }
    MenuSheet(
        visible = picked != null,
        onDismiss = { menuId = null },
        items = if (picked == null) {
            emptyList()
        } else {
            listOf(
                MenuItem("Run now", IconName.PlayArrow, onClick = { onRun(picked.id) }),
                if (picked.isPaused) {
                    MenuItem("Resume", IconName.PlayCircle, onClick = { onResume(picked.id) })
                } else {
                    MenuItem("Pause", IconName.PauseCircle, onClick = { onPause(picked.id) })
                },
                MenuItem("Edit", IconName.Edit, onClick = { onEdit(picked) }),
                MenuItem("Delete", IconName.Delete, danger = true, onClick = { deleteId = picked.id }),
            )
        },
    )
    state.jobs.firstOrNull { it.id == deleteId }?.let { job ->
        ConfirmDialog(
            title = "Delete this job?",
            body = "“${job.title}” stops running and can’t be restored.",
            confirmText = "Delete",
            onConfirm = { onDelete(job.id); deleteId = null },
            onDismiss = { deleteId = null },
            danger = true,
        )
    }
}

private fun sample() = CronUiState(
    jobs = listOf(
        CronJobDto("1", "Nightly backup", "Run the backup", CronScheduleDto("cron", "0 3 * * *", "0 3 * * *"), enabled = true, state = "scheduled", nextRunAt = "2999-01-01T03:00:00+00:00", deliver = JsonPrimitive("local")),
        CronJobDto("2", "Inbox triage", "Summarize mail", CronScheduleDto("cron", "*/30 8-20 * * 1-5", null), enabled = true, state = "scheduled", nextRunAt = null),
        CronJobDto("3", "Paper digest", "Digest", CronScheduleDto("cron", "0 7 * * 1", null), enabled = false, state = "paused"),
    ),
)

@Composable
private fun CronPreview(dark: Boolean) = TsukaimaTheme(darkTheme = dark) { CronContent(sample()) }

@Preview(name = "Cron light", heightDp = 600)
@Composable
private fun CronLightPreview() = CronPreview(false)

@Preview(name = "Cron dark", heightDp = 600)
@Composable
private fun CronDarkPreview() = CronPreview(true)
