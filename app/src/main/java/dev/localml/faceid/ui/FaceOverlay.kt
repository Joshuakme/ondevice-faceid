package dev.localml.faceid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.localml.faceid.sdk.CoordinateMapper
import dev.localml.faceid.sdk.FaceBox
import dev.localml.faceid.sdk.FrameInfo

/**
 * Draws detected face boxes over the camera preview. Must be laid out with exactly the same size
 * as the [CameraPreview] it overlays, since [CoordinateMapper.toView] assumes the canvas *is* the
 * (FILL_CENTER, mirrored) preview view.
 *
 * @param label optional text per face (e.g. matched name and score); null draws no label.
 */
@Composable
fun FaceOverlay(
    frame: FrameInfo?,
    modifier: Modifier = Modifier,
    mirror: Boolean = true,
    color: Color = Color(0xFFF0B90B),
    label: (FaceBox) -> String? = { face -> face.trackingId?.let { "#$it" } },
) {
    val textMeasurer = rememberTextMeasurer()
    Canvas(modifier) {
        val f = frame ?: return@Canvas
        val stroke = Stroke(width = 3.dp.toPx())
        val corner = CornerRadius(12.dp.toPx())
        for (face in f.faces) {
            val rect = CoordinateMapper.toView(
                face.bounds, f.imageWidth, f.imageHeight, size.width, size.height, mirror,
            )
            drawRoundRect(
                color = color,
                topLeft = Offset(rect.left, rect.top),
                size = Size(rect.width(), rect.height()),
                cornerRadius = corner,
                style = stroke,
            )
            val text = label(face) ?: continue
            val layout = textMeasurer.measure(
                text,
                style = TextStyle(color = Color.Black, fontSize = 13.sp),
            )
            val pad = 4.dp.toPx()
            val tagTop = (rect.top - layout.size.height - 2 * pad).coerceAtLeast(0f)
            drawRoundRect(
                color = color,
                topLeft = Offset(rect.left, tagTop),
                size = Size(layout.size.width + 2 * pad, layout.size.height + 2 * pad),
                cornerRadius = CornerRadius(pad),
            )
            drawText(layout, topLeft = Offset(rect.left + pad, tagTop + pad))
        }
    }
}
