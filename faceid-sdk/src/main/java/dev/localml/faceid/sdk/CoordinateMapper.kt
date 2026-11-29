package dev.localml.faceid.sdk

import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.max

/** Helpers for drawing [FaceBox]es over a camera preview. */
public object CoordinateMapper {

    /**
     * Maps a box from upright analysis-image coordinates to a `PreviewView` that uses
     * `ScaleType.FILL_CENTER`, mirroring horizontally for the front camera.
     *
     * FILL_CENTER scales the image uniformly until it covers the whole view, then centre-crops
     * the overflow: `scale = max(viewW / imgW, viewH / imgH)`, `offset = (view - img * scale) / 2`.
     * The front-camera preview is mirrored but analysis frames are not, so with [mirror] the x
     * axis is flipped after scaling (left and right swap, keeping the rect well-formed).
     *
     * Assumes preview and analysis share the same aspect ratio (e.g. both 4:3) and that the
     * overlay is laid out exactly over the preview view.
     *
     * @param bounds box in upright analysis-image pixels (as in [FaceBox.bounds]).
     * @param imageWidth upright analysis image width ([FrameInfo.imageWidth]).
     * @param imageHeight upright analysis image height ([FrameInfo.imageHeight]).
     * @param viewWidth preview view width in pixels.
     * @param viewHeight preview view height in pixels.
     * @param mirror flip horizontally; true for the (mirrored) front-camera preview.
     * @return the box in view pixels; an empty rect if the image size is not positive.
     */
    public fun toView(
        bounds: Rect,
        imageWidth: Int,
        imageHeight: Int,
        viewWidth: Float,
        viewHeight: Float,
        mirror: Boolean = true,
    ): RectF {
        val m = mapToView(
            bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(),
            imageWidth, imageHeight, viewWidth, viewHeight, mirror,
        )
        return RectF(m[0], m[1], m[2], m[3])
    }
}

/**
 * Pure math behind [CoordinateMapper.toView], returning `[left, top, right, bottom]`. Kept free of
 * `android.graphics` so it runs in plain JVM unit tests (framework classes are stubs there).
 */
internal fun mapToView(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    imageWidth: Int,
    imageHeight: Int,
    viewWidth: Float,
    viewHeight: Float,
    mirror: Boolean,
): FloatArray {
    if (imageWidth <= 0 || imageHeight <= 0) return FloatArray(4)
    val scale = max(viewWidth / imageWidth, viewHeight / imageHeight)
    val offsetX = (viewWidth - imageWidth * scale) / 2f
    val offsetY = (viewHeight - imageHeight * scale) / 2f

    val l = left * scale + offsetX
    val r = right * scale + offsetX
    val t = top * scale + offsetY
    val b = bottom * scale + offsetY

    return if (mirror) floatArrayOf(viewWidth - r, t, viewWidth - l, b) else floatArrayOf(l, t, r, b)
}
