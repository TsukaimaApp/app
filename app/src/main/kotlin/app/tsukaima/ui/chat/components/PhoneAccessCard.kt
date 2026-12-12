package app.tsukaima.ui.chat.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.DeviceChoice
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DevicePrompts
import app.tsukaima.domain.device.HealthMetric
import app.tsukaima.ui.components.ButtonSize
import app.tsukaima.ui.components.IconName
import app.tsukaima.ui.components.MenuItem
import app.tsukaima.ui.components.MenuSheet
import app.tsukaima.ui.components.PrimaryButton
import app.tsukaima.ui.components.SecondaryButton
import app.tsukaima.ui.components.Tone
import app.tsukaima.ui.components.TsukaimaIcon
import app.tsukaima.ui.components.floatShadow
import app.tsukaima.ui.theme.Dimens
import app.tsukaima.ui.theme.TsukaimaShapes
import app.tsukaima.ui.theme.TsukaimaType
import app.tsukaima.ui.theme.tsukaima
import java.util.Locale

/**
 * Hermes asks this phone for something (the Hermes Mobile plugin's `mobile_*` tools): the approval card's sibling.
 * Same frame, type and buttons, on the lavender wash with the accent icon, so a request for the phone's own data is
 * told apart from a command at a glance. What is asked shows as plain facts: the categories as chips, then the period
 * or the entry. "Allow for…" offers the wider choices: this session, and always for exactly the kinds shown.
 *
 * [compact] is the voice screen's and the assistant sheet's card (D10): the same wording, colours and buttons in less
 * room. It has no outer margin of its own (the host places it), tighter padding and the small buttons, and all above
 * the buttons (the title, the tool label, the chips and the facts) scrolls while the buttons stay: given less height
 * than it wants (a landscape sheet halved by a held picture), the card shortens that part, so Allow and Deny stay on
 * screen. Both variants' controls take 48dp of room ([minimumInteractiveComponentSize], D4) with the same look.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhoneAccessCard(prompt: DevicePrompt, onChoice: (DeviceChoice) -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val colors = MaterialTheme.tsukaima
    val shape = TsukaimaShapes.card
    var scopesOpen by rememberSaveable(prompt.request.id) { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (compact) Modifier else Modifier.padding(horizontal = Dimens.gutter, vertical = 8.dp))
            .floatShadow(shape)
            .background(colors.accentWash, shape)
            .border(1.dp, colors.accentSelected, shape)
            .padding(if (compact) 12.dp else 16.dp),
    ) {
        if (compact) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { Asked(prompt, compact = true) }
        } else {
            Asked(prompt, compact = false)
        }
        // Flows, so a large font moves the Deny/Allow pair (kept whole) under "Allow for…" instead of squeezing it.
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 8.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val size = if (compact) ButtonSize.Sm else ButtonSize.Md
            Text(
                text = "Allow for…",
                style = TsukaimaType.caption,
                color = colors.accentPressed,
                modifier = Modifier
                    .weight(1f)
                    .minimumInteractiveComponentSize()
                    .heightIn(min = Dimens.hit)
                    .clickable(role = Role.Button) { scopesOpen = true }
                    .padding(horizontal = 4.dp)
                    .wrapContentHeight(Alignment.CenterVertically),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                SecondaryButton("Deny", { onChoice(DeviceChoice.Deny) }, Modifier.minimumInteractiveComponentSize(), tone = Tone.Danger, size = size)
                PrimaryButton("Allow", { onChoice(DeviceChoice.Once) }, Modifier.minimumInteractiveComponentSize(), icon = IconName.Check, size = size)
            }
        }
    }
    MenuSheet(
        visible = scopesOpen,
        onDismiss = { scopesOpen = false },
        items = listOf(
            MenuItem("This session", IconName.History) { onChoice(DeviceChoice.Session) },
            MenuItem(alwaysLabel(prompt), IconName.Check) { onChoice(DeviceChoice.Always) },
        ),
    )
}

/** The title, the tool's label, then the categories asked for as chips and the plain facts under them, on the raised panel. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Asked(prompt: DevicePrompt, compact: Boolean) {
    val colors = MaterialTheme.tsukaima
    Row(
        modifier = Modifier.padding(bottom = if (compact) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TsukaimaIcon(
            when (prompt.capability) {
                Capability.Health -> IconName.MonitorHeart
                Capability.Calendar -> IconName.Event
                Capability.Location -> IconName.LocationOn
                Capability.Alarms -> IconName.Alarm
                Capability.Contacts -> IconName.Person
            },
            contentDescription = null, size = 20.dp, tint = colors.accentPressed,
        )
        Text(prompt.title, style = TsukaimaType.statusLine, color = colors.ink1)
    }
    Text(prompt.tool.uppercase(), style = TsukaimaType.label, color = colors.ink2, modifier = Modifier.padding(bottom = 6.dp))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceRaised, TsukaimaShapes.code)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            prompt.chips.forEach { chip ->
                Text(
                    text = chip,
                    style = TsukaimaType.caption,
                    color = colors.ink1,
                    modifier = Modifier
                        .background(colors.accentWash, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        prompt.facts.forEach { Text(it, style = TsukaimaType.caption, color = colors.ink2) }
    }
}

/**
 * "Always for these" for several kinds of data, "Always for heart rate" for one. The one kind is named from its grant
 * key (`health.read:heart_rate`), not the chip: chips can be several words ("Resting heart rate") or a logged entry
 * ("Body fat 21.5 %").
 *
 * Other capabilities are named from their grant keys too, in Settings' words ([DevicePrompts.grantLabel]), not from
 * the tool: one key can cover more than the tool asked for, and the choice must say so. Setting an alarm grants
 * `alarms.manage`, which also lets Hermes cancel alarms unasked, so it reads "Always for alarms: set and cancel",
 * never "Always for alarms: set".
 */
internal fun alwaysLabel(prompt: DevicePrompt): String =
    when {
        prompt.capability != Capability.Health && prompt.keys.isNotEmpty() ->
            "Always for " + prompt.keys.sorted().joinToString(", ") { key ->
                DevicePrompts.grantLabel(key).replaceFirstChar { it.lowercase(Locale.ENGLISH) }
            }
        prompt.capability != Capability.Health -> "Always for " + prompt.tool.lowercase().replace(" · ", ": ")
        prompt.keys.size == 1 -> {
            val metric = HealthMetric.ofWire(prompt.keys.single().substringAfter(':'))
            "Always for " + (metric?.label?.lowercase(Locale.ENGLISH) ?: prompt.chips.first().lowercase())
        }
        else -> "Always for these"
    }
