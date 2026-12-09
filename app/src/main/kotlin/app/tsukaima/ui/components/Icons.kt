package app.tsukaima.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.VerticalSplit
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tsukaima.ui.theme.tsukaima

/**
 * The icon vocabulary from design/HANDOFF.md (Material Symbols Rounded names), one entry per
 * name; [symbol] is the original snake_case Symbols name.
 *
 * Substitutions: the compose `material-icons-extended` set is the classic Material Icons set,
 * not Material Symbols, so glyphs are the Rounded-style classic equivalents at the default
 * weight (Symbols' weight 300 has no counterpart). Every name has an exact-name `Rounded`
 * match; no glyph had to be swapped for a different one. `arrow_back`, `chat`, `send`, `open_in_new`
 * and `receipt_long` resolve to `Icons.AutoMirrored.Rounded.*` (the non-mirrored variants are
 * deprecated and the glyphs flip in RTL, which is the intended behaviour).
 */
enum class IconName(val symbol: String) {
    Menu("menu"),
    MoreVert("more_vert"),
    ExpandMore("expand_more"),
    Add("add"),
    ArrowUpward("arrow_upward"),
    ArrowBack("arrow_back"),
    Close("close"),
    Check("check"),
    ContentCopy("content_copy"),
    Terminal("terminal"),
    Psychology("psychology"),
    Error("error"),
    GppMaybe("gpp_maybe"),
    Link("link"),
    Settings("settings"),
    MonitorHeart("monitor_heart"),
    Schedule("schedule"),
    PauseCircle("pause_circle"),
    PlayCircle("play_circle"),
    PlayArrow("play_arrow"),
    RestartAlt("restart_alt"),
    Refresh("refresh"),
    History("history"),
    ChevronRight("chevron_right"),
    Dns("dns"),
    StopCircle("stop_circle"),
    Forum("forum"),
    Chat("chat"),
    Memory("memory"),
    Folder("folder"),
    Edit("edit"),
    Archive("archive"),
    Unarchive("unarchive"),
    Delete("delete"),
    RadioButtonUnchecked("radio_button_unchecked"),
    ReceiptLong("receipt_long"),
    BarChart("bar_chart"),
    OpenInNew("open_in_new"),
    CloudOff("cloud_off"),
    Send("send"),
    Tag("tag"),

    /** Not in the handoff: the clarify card header (v0.2.0). */
    Help("help"),

    /** Not in the handoff: attachment chips (v0.2.0). */
    AttachFile("attach_file"),
    Image("image"),

    /** Not in the handoff: `MEDIA:` file cards (v0.3.0). */
    Download("download"),
    Description("description"),
    VideoFile("video_file"),
    AudioFile("audio_file"),
    FolderZip("folder_zip"),
    InsertDriveFile("insert_drive_file"),

    /** Not in the handoff (v0.4.0): Stop in the composer, the masked-prompt card and its show/hide toggle. */
    Stop("stop"),
    Key("key"),
    Visibility("visibility"),
    VisibilityOff("visibility_off"),

    /** Not in the handoff (v0.4.0): Settings → Sign out. */
    Logout("logout"),

    /** Not in the handoff (v0.5.0): Compact context, subagent rows, the tool output-risk note. */
    Compress("compress"),
    AccountTree("account_tree"),
    Warning("warning"),

    /** Not in the handoff (v0.6.0): voice mode. */
    Mic("mic"),
    MicOff("mic_off"),
    Keyboard("keyboard"),

    /** Not in the handoff (v0.6.1): voice language picker. */
    Translate("translate"),

    /** Not in the handoff (v0.7.0): speech recognition (phone or Hermes). */
    GraphicEq("graphic_eq"),

    /** Not in the handoff (v0.8.0): PDF attachment chips. */
    PictureAsPdf("picture_as_pdf"),

    /** Not in the handoff (v0.8.0): an image in a reply that failed to load. */
    BrokenImage("broken_image"),

    /** Not in the handoff (v0.8.0): speech output (phone or Hermes). */
    VolumeUp("volume_up"),

    /** Not in the handoff (v0.10.2): the message menu's "Select text". */
    SelectAll("select_all"),

    /** Not in the handoff (v0.11.0): the drawer's Pin / Unpin. */
    PushPin("push_pin"),
    ArrowDownward("arrow_downward"),
    AutoAwesome("auto_awesome"),
    Checklist("checklist"),
    Notifications("notifications"),
    Palette("palette"),
    VerticalSplit("vertical_split"),
    Search("search"),
    Share("share"),
    PhotoCamera("photo_camera"),
    LocationOn("location_on"),
    Lock("lock"),
    Pause("pause"),
    Event("event"),
    Alarm("alarm"),
    Person("person"),
}

/** Pure lookup, safe from JVM unit tests (no Android context involved). */
fun iconFor(name: IconName): ImageVector = when (name) {
    IconName.Menu -> Icons.Rounded.Menu
    IconName.MoreVert -> Icons.Rounded.MoreVert
    IconName.ExpandMore -> Icons.Rounded.ExpandMore
    IconName.ArrowDownward -> Icons.Rounded.ArrowDownward
    IconName.AutoAwesome -> Icons.Rounded.AutoAwesome
    IconName.Event -> Icons.Rounded.Event
    IconName.Alarm -> Icons.Rounded.Alarm
    IconName.Person -> Icons.Rounded.Person
    IconName.Checklist -> Icons.Rounded.Checklist
    IconName.Notifications -> Icons.Rounded.Notifications
    IconName.Palette -> Icons.Rounded.Palette
    IconName.VerticalSplit -> Icons.Rounded.VerticalSplit
    IconName.Search -> Icons.Rounded.Search
    IconName.Share -> Icons.Rounded.Share
    IconName.PhotoCamera -> Icons.Rounded.PhotoCamera
    IconName.LocationOn -> Icons.Rounded.LocationOn
    IconName.Lock -> Icons.Rounded.Lock
    IconName.Pause -> Icons.Rounded.Pause
    IconName.Add -> Icons.Rounded.Add
    IconName.ArrowUpward -> Icons.Rounded.ArrowUpward
    IconName.ArrowBack -> Icons.AutoMirrored.Rounded.ArrowBack
    IconName.Close -> Icons.Rounded.Close
    IconName.Check -> Icons.Rounded.Check
    IconName.ContentCopy -> Icons.Rounded.ContentCopy
    IconName.SelectAll -> Icons.Rounded.SelectAll
    IconName.PushPin -> Icons.Rounded.PushPin
    IconName.Terminal -> Icons.Rounded.Terminal
    IconName.Psychology -> Icons.Rounded.Psychology
    IconName.Error -> Icons.Rounded.Error
    IconName.GppMaybe -> Icons.Rounded.GppMaybe
    IconName.Link -> Icons.Rounded.Link
    IconName.Settings -> Icons.Rounded.Settings
    IconName.MonitorHeart -> Icons.Rounded.MonitorHeart
    IconName.Schedule -> Icons.Rounded.Schedule
    IconName.PauseCircle -> Icons.Rounded.PauseCircle
    IconName.PlayCircle -> Icons.Rounded.PlayCircle
    IconName.PlayArrow -> Icons.Rounded.PlayArrow
    IconName.RestartAlt -> Icons.Rounded.RestartAlt
    IconName.Refresh -> Icons.Rounded.Refresh
    IconName.History -> Icons.Rounded.History
    IconName.ChevronRight -> Icons.Rounded.ChevronRight
    IconName.Dns -> Icons.Rounded.Dns
    IconName.StopCircle -> Icons.Rounded.StopCircle
    IconName.Forum -> Icons.Rounded.Forum
    IconName.Chat -> Icons.AutoMirrored.Rounded.Chat
    IconName.Memory -> Icons.Rounded.Memory
    IconName.Folder -> Icons.Rounded.Folder
    IconName.Edit -> Icons.Rounded.Edit
    IconName.Archive -> Icons.Rounded.Archive
    IconName.Unarchive -> Icons.Rounded.Unarchive
    IconName.Delete -> Icons.Rounded.Delete
    IconName.RadioButtonUnchecked -> Icons.Rounded.RadioButtonUnchecked
    IconName.ReceiptLong -> Icons.AutoMirrored.Rounded.ReceiptLong
    IconName.BarChart -> Icons.Rounded.BarChart
    IconName.OpenInNew -> Icons.AutoMirrored.Rounded.OpenInNew
    IconName.CloudOff -> Icons.Rounded.CloudOff
    IconName.Send -> Icons.AutoMirrored.Rounded.Send
    IconName.Tag -> Icons.Rounded.Tag
    IconName.Help -> Icons.AutoMirrored.Rounded.HelpOutline
    IconName.AttachFile -> Icons.Rounded.AttachFile
    IconName.Image -> Icons.Rounded.Image
    IconName.Download -> Icons.Rounded.Download
    IconName.Description -> Icons.Rounded.Description
    IconName.VideoFile -> Icons.Rounded.VideoFile
    IconName.AudioFile -> Icons.Rounded.AudioFile
    IconName.FolderZip -> Icons.Rounded.FolderZip
    IconName.InsertDriveFile -> Icons.AutoMirrored.Rounded.InsertDriveFile
    IconName.Stop -> Icons.Rounded.Stop
    IconName.Mic -> Icons.Rounded.Mic
    IconName.MicOff -> Icons.Rounded.MicOff
    IconName.Keyboard -> Icons.Rounded.Keyboard
    IconName.Translate -> Icons.Rounded.Translate
    IconName.GraphicEq -> Icons.Rounded.GraphicEq
    IconName.PictureAsPdf -> Icons.Rounded.PictureAsPdf
    IconName.BrokenImage -> Icons.Rounded.BrokenImage
    IconName.VolumeUp -> Icons.AutoMirrored.Rounded.VolumeUp
    IconName.Key -> Icons.Rounded.Key
    IconName.Visibility -> Icons.Rounded.Visibility
    IconName.VisibilityOff -> Icons.Rounded.VisibilityOff
    IconName.Logout -> Icons.AutoMirrored.Rounded.Logout
    IconName.Compress -> Icons.Rounded.Compress
    IconName.AccountTree -> Icons.Rounded.AccountTree
    IconName.Warning -> Icons.Rounded.Warning
}

/**
 * An icon. [contentDescription] is required so every call site decides: null for a decorative icon (`aria-hidden`
 * in the design, or one whose meaning a neighbouring label already carries), text when the icon is the sole carrier
 * of meaning. Default tint is ink2, matching the `--ink-2` context.
 */
@Composable
fun TsukaimaIcon(
    name: IconName,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    tint: Color = MaterialTheme.tsukaima.ink2,
) {
    Icon(
        imageVector = iconFor(name),
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint,
    )
}
