package app.tsukaima.ui.voice

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.tsukaima.domain.assist.AssistSheetPolicy
import app.tsukaima.domain.assist.Frame
import app.tsukaima.domain.assist.Selection
import app.tsukaima.ui.theme.TsukaimaShapes
import app.tsukaima.ui.theme.TsukaimaType
import app.tsukaima.ui.theme.tsukaima
import kotlin.math.hypot

/** Light `ink1` at 50 %: what is outside the frame. */
private val Dim = Color(0xFF272220).copy(alpha = 0.5f)

/** Light `ink1` at 18 %: the held picture before anything is circled. */
private val Veil = Color(0xFF272220).copy(alpha = 0.18f)

private val Pad = 12.dp
private val MinSide = 48.dp
private val HandleRadius = 11.dp
private val HandleReach = 28.dp
private val FrameCorner = 18.dp

/**
 * The picture of the screen under the assistant sheet, and the selection on it (canvas board "C"): the user draws
 * a loose loop, which becomes a tidy frame around what was circled when the finger lifts ([onFrame]); the frame's
 * corners stay draggable, and letting one go reports the corrected frame. A tap that draws nothing is [onDismiss],
 * as a tap on the plain scrim is. [selectable] false (the whole screen went, or the picture is unreadable) shows
 * the frame, if any, without taking touches for a new one. [layerSize] reports the layer's size in pixels, which
 * frames are measured in.
 */
@Composable
fun ScreenLayer(
    shot: ImageBitmap,
    frame: Frame?,
    held: Boolean,
    selectable: Boolean,
    onFrame: (Frame, Float, Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.tsukaima
    val density = LocalDensity.current
    val pad = with(density) { Pad.toPx() }
    val minSide = with(density) { MinSide.toPx() }
    val reach = with(density) { HandleReach.toPx() }
    val handle = with(density) { HandleRadius.toPx() }
    val corner = with(density) { FrameCorner.toPx() }
    val stroke = remember { mutableStateListOf<Offset>() }
    // The frame being dragged by a corner; null while none is.
    var dragged by remember { mutableStateOf<Frame?>(null) }
    val shown = dragged ?: frame

    Box(modifier.fillMaxSize()) {
        Image(shot, contentDescription = null, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
        Canvas(
            Modifier
                .fillMaxSize()
                .semantics { contentDescription = "Picture of the screen. Draw around a part to ask about it." }
                .pointerInput(onDismiss, frame) {
                    detectTapGestures { at ->
                        // A tap on the frame or one of its handles is a missed drag, not a wish to leave.
                        val f = frame
                        val inside = f != null && at.x in (f.left - reach)..(f.right + reach) && at.y in (f.top - reach)..(f.bottom + reach)
                        if (!inside) onDismiss()
                    }
                }
                .pointerInput(selectable, frame) {
                    if (!selectable) return@pointerInput
                    var cornerIndex = -1
                    detectDragGestures(
                        onDragStart = { at ->
                            stroke.clear()
                            cornerIndex = frame?.let { f ->
                                listOf(Offset(f.left, f.top), Offset(f.right, f.top), Offset(f.left, f.bottom), Offset(f.right, f.bottom))
                                    .indexOfFirst { hypot(it.x - at.x, it.y - at.y) <= reach }
                            } ?: -1
                            if (cornerIndex < 0) stroke += at else dragged = frame
                        },
                        onDragEnd = {
                            val w = size.width.toFloat()
                            val h = size.height.toFloat()
                            if (cornerIndex >= 0) {
                                dragged?.let { onFrame(it, w, h) }
                            } else {
                                Selection.frame(stroke.map { it.x to it.y }, w, h, pad, minSide)?.let { onFrame(it, w, h) }
                            }
                            dragged = null
                            stroke.clear()
                        },
                        onDragCancel = {
                            dragged = null
                            stroke.clear()
                        },
                    ) { change, _ ->
                        change.consume()
                        val at = change.position
                        val current = dragged
                        if (cornerIndex >= 0 && current != null) {
                            dragged = Selection.moveCorner(current, cornerIndex, at.x, at.y, size.width.toFloat(), size.height.toFloat(), minSide)
                        } else {
                            stroke += at
                        }
                    }
                },
        ) {
            val f = shown
            if (f == null) {
                drawRect(Veil)
            } else {
                // The dim outside the frame, as four bands around it.
                drawRect(Dim, Offset.Zero, Size(size.width, f.top))
                drawRect(Dim, Offset(0f, f.bottom), Size(size.width, size.height - f.bottom))
                drawRect(Dim, Offset(0f, f.top), Size(f.left, f.height))
                drawRect(Dim, Offset(f.right, f.top), Size(size.width - f.right, f.height))
                drawRoundRect(
                    colors.accent, Offset(f.left, f.top), Size(f.width, f.height), CornerRadius(corner, corner),
                    style = Stroke(width = 2.5.dp.toPx()),
                )
                if (selectable) {
                    listOf(Offset(f.left, f.top), Offset(f.right, f.top), Offset(f.left, f.bottom), Offset(f.right, f.bottom)).forEach { c ->
                        drawCircle(colors.surfaceRaised, handle, c)
                        drawCircle(colors.accent, handle, c, style = Stroke(width = 2.5.dp.toPx()))
                    }
                }
            }
            if (stroke.size > 1) {
                val path = Path().apply {
                    moveTo(stroke[0].x, stroke[0].y)
                    for (i in 1 until stroke.size) lineTo(stroke[i].x, stroke[i].y)
                }
                drawPath(path, colors.accent, style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        if (held && shown == null && stroke.isEmpty()) {
            Text(
                AssistSheetPolicy.HINT,
                style = TsukaimaType.caption,
                color = Color(0xFFFFFDF7),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(top = 16.dp)
                    .background(Color(0xFF272220).copy(alpha = 0.78f), TsukaimaShapes.pill)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}
