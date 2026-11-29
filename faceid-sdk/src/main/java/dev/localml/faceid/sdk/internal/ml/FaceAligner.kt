package dev.localml.faceid.sdk.internal.ml

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * Normalizes face crops before embedding.
 *
 * Face recognition models are trained on aligned faces (eyes level, face centered). Feeding a
 * tilted head produces a noticeably different embedding for the same person, which raises the
 * false-reject rate; in-plane (roll) alignment is cheap and recovers most of that accuracy.
 */
internal object FaceAligner {

    private const val MIN_SIDE_PX = 16f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /**
     * Rotates [source] around the eye midpoint so the eyes are horizontal, then crops a square
     * around [box] (expanded by [margin]) and scales it to [outSize]x[outSize].
     *
     * Rotation, crop and scale are composed into a single [Matrix] and drawn once, so no
     * intermediate full-frame rotated bitmap is allocated.
     *
     * The crop square is clamped to the source bounds (shrunk/shifted as needed). After rotation
     * a corner may still fall slightly outside the frame; that area is left black, which the
     * model tolerates far better than a misaligned face.
     *
     * Falls back to a plain (unrotated) crop when either eye is null.
     *
     * @return the aligned crop, or null if the box is degenerate or lies outside the image.
     */
    fun alignAndCrop(
        source: Bitmap,
        box: Rect,
        leftEye: PointF?,
        rightEye: PointF?,
        outSize: Int = 112,
        margin: Float = 0.2f,
    ): Bitmap? {
        if (box.width() <= 0 || box.height() <= 0 || outSize <= 0) return null
        if (!Rect.intersects(box, Rect(0, 0, source.width, source.height))) return null

        // Square crop centered on the face box, clamped to the image.
        var side = max(box.width(), box.height()) * (1f + margin)
        side = min(side, min(source.width, source.height).toFloat())
        if (side < MIN_SIDE_PX) return null
        val half = side / 2f
        val cx = box.exactCenterX().coerceIn(half, source.width - half)
        val cy = box.exactCenterY().coerceIn(half, source.height - half)

        val matrix = Matrix()
        var centerX = cx
        var centerY = cy
        if (leftEye != null && rightEye != null) {
            // Order by x so the angle is in (-90°, 90°) regardless of mirroring / which landmark
            // ML Kit calls "left" (it is the subject's left, i.e. image-right when unmirrored).
            val (a, b) = if (leftEye.x <= rightEye.x) leftEye to rightEye else rightEye to leftEye
            val angle = Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())).toFloat()
            val mx = (a.x + b.x) / 2f
            val my = (a.y + b.y) / 2f
            matrix.postRotate(-angle, mx, my)
            // Where the crop center lands after rotation; crop around that point.
            val pt = floatArrayOf(cx, cy)
            matrix.mapPoints(pt)
            centerX = pt[0]
            centerY = pt[1]
        }
        matrix.postTranslate(half - centerX, half - centerY)
        val scale = outSize / side
        matrix.postScale(scale, scale)

        val out = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(source, matrix, paint)
        return out
    }
}
