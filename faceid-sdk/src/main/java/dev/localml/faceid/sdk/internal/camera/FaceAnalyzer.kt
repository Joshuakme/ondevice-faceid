package dev.localml.faceid.sdk.internal.camera

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import dev.localml.faceid.sdk.internal.ml.AffineWarp
import dev.localml.faceid.sdk.internal.ml.Embedding
import dev.localml.faceid.sdk.internal.ml.EmbeddingEngine
import dev.localml.faceid.sdk.internal.ml.FaceAligner
import dev.localml.faceid.sdk.internal.ml.FaceEmbedder
import dev.localml.faceid.sdk.internal.ml.FaceSignals
import dev.localml.faceid.sdk.internal.nativebridge.NativePreprocessor
import java.io.Closeable
import kotlin.math.abs

/** A detected face in upright image coordinates. [embedding] is set only for the primary face. */
internal data class DetectedFace(
    val boundingBox: Rect,
    val trackingId: Int?,
    val signals: FaceSignals,
    val embedding: FloatArray? = null,
)

/**
 * Per-frame output of [FaceAnalyzer].
 *
 * @property imageWidth upright (rotation-applied) frame width; [DetectedFace.boundingBox] uses this space.
 * @property imageHeight upright (rotation-applied) frame height.
 * @property fps smoothed analysis throughput.
 * @property detectMs ML Kit detection latency for this frame.
 * @property embedMs TFLite inference latency for this frame, or 0 if no embedding was computed.
 * @property preprocessMs fused YUV warp + normalization time for this frame, or 0 if no embedding.
 * @property backend embedder backend ("GPU" / "CPU xN").
 * @property timestampMs monotonic time the frame was processed (`SystemClock.elapsedRealtime()`);
 *   carried in the result so session state machines stay pure and JVM-testable.
 */
internal data class AnalysisResult(
    val imageWidth: Int,
    val imageHeight: Int,
    val faces: List<DetectedFace>,
    val fps: Float,
    val detectMs: Long,
    val embedMs: Long,
    val preprocessMs: Long,
    val backend: String,
    val timestampMs: Long,
)

/** Thresholds shared by the analyzer's embedding gate and the sessions' user guidance. */
internal object QualityGate {
    /** Minimum face box width (upright px) worth embedding: smaller faces lack detail at 112x112. */
    const val MIN_EMBED_FACE_PX = 80

    /** Maximum |yaw| in degrees: strong yaw self-occludes half the face. */
    const val MAX_EMBED_YAW = 20f

    fun passes(boxWidth: Int, yaw: Float): Boolean =
        boxWidth >= MIN_EMBED_FACE_PX && abs(yaw) <= MAX_EMBED_YAW
}

/**
 * CameraX analyzer: ML Kit face detection on every frame, plus optional TFLite embedding of the
 * largest face.
 *
 * **Preprocessing**: the embedding input is produced by ONE pass over the raw YUV_420_888 frame
 * ([AffineWarp] / `libfaceid_native`): for each of the 112x112 output pixels an inverse affine
 * transform locates the source point in the unrotated frame, which is bilinearly sampled,
 * converted to RGB and normalized straight into TFLite's direct input buffer. This fuses what
 * used to be `toBitmap()` + rotate + align/crop + scale + normalize (two full-frame Bitmaps per
 * embedded frame) into ~12.5k pixel evaluations with no Bitmap at all.
 *
 * **Backpressure**: detection is awaited synchronously on the analysis thread and the
 * [ImageProxy] is only closed afterwards. Combined with `STRATEGY_KEEP_ONLY_LATEST`, CameraX
 * drops frames while we are busy instead of queueing them, so latency stays bounded at one frame
 * and memory does not grow on slow devices.
 *
 * **Threading**: [analyze] runs on the host's analysis executor, which must be single-threaded
 * (frame order and the FPS estimator assume it). Model access goes through [EmbeddingEngine],
 * which serializes inference itself. [onResult] is invoked on the analysis thread.
 *
 * @param engine the client's (locked) embedder.
 * @param nativePreprocessing warp with the C++ implementation (already verified loadable) instead
 *   of the Kotlin one.
 * @param embeddingEnabled polled per frame; embedding is skipped when false, which roughly halves
 *   per-frame work during phases that only need detection (e.g. liveness).
 * @param onResult receives one [AnalysisResult] per processed frame.
 */
internal class FaceAnalyzer(
    private val engine: EmbeddingEngine,
    private val nativePreprocessing: Boolean,
    private val embeddingEnabled: () -> Boolean,
    private val onResult: (AnalysisResult) -> Unit,
) : ImageAnalysis.Analyzer, Closeable {

    @Volatile
    private var closed = false

    private val detector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST) // real-time over max accuracy
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)        // eyes for alignment
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL) // blink/smile for liveness
            .setMinFaceSize(MIN_FACE_FRACTION) // ignore distant faces: cheaper, and too small to verify anyway
            .enableTracking() // trackingId powers the anti face-swap check
            .build()
    )

    private var lastFrameMs = 0L
    private var fps = 0f

    // Per-frame scratch, reused (analysis is single-threaded): no allocation for the matrix.
    private val inverseAffine = FloatArray(6)
    private var lastPreprocessNs = 0L
    private var warpErrorLogged = false

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        try {
            if (closed) return
            val mediaImage = imageProxy.image ?: return
            val rotation = imageProxy.imageInfo.rotationDegrees
            val uprightW = if (rotation % 180 == 0) imageProxy.width else imageProxy.height
            val uprightH = if (rotation % 180 == 0) imageProxy.height else imageProxy.width

            // Passing rotationDegrees lets ML Kit return boxes/landmarks in upright coordinates.
            val input = InputImage.fromMediaImage(mediaImage, rotation)
            val detectStart = SystemClock.elapsedRealtime()
            val faces: List<Face> = Tasks.await(detector.process(input))
            val detectMs = SystemClock.elapsedRealtime() - detectStart

            val primary = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
            var embedMs = 0L
            var preprocessMs = 0L
            val primaryEmbedding: FloatArray? =
                if (embeddingEnabled() && primary != null && passesQualityGate(primary)) {
                    lastPreprocessNs = 0L
                    embedPrimary(imageProxy, rotation, primary)?.let {
                        embedMs = it.inferenceMs
                        preprocessMs = lastPreprocessNs / 1_000_000L
                        it.vector
                    }
                } else null

            val detected = faces.map { face ->
                DetectedFace(
                    boundingBox = face.boundingBox,
                    trackingId = face.trackingId,
                    signals = face.toSignals(),
                    embedding = if (face === primary) primaryEmbedding else null,
                )
            }

            if (closed) return
            onResult(
                AnalysisResult(
                    imageWidth = uprightW,
                    imageHeight = uprightH,
                    faces = detected,
                    fps = updateFps(),
                    detectMs = detectMs,
                    embedMs = embedMs,
                    preprocessMs = preprocessMs,
                    backend = engine.backend,
                    timestampMs = SystemClock.elapsedRealtime(),
                )
            )
        } catch (e: Exception) {
            // Never let one bad frame kill the analysis pipeline (also covers a detector closed mid-frame).
            if (!closed) Log.w(TAG, "Frame analysis failed", e)
        } finally {
            imageProxy.close() // must always run, or CameraX stops delivering frames
        }
    }

    /**
     * Only embed faces that are likely to produce a reliable template. Small faces lack detail
     * after upscaling to 112x112, and strong yaw self-occludes half the face; both push the
     * embedding away from the frontal enrollment template, inflating false rejects (and,
     * during enrollment, poisoning the stored template). Skipping is cheaper than a bad match.
     */
    private fun passesQualityGate(face: Face): Boolean =
        QualityGate.passes(face.boundingBox.width(), face.headEulerAngleY)

    private fun embedPrimary(imageProxy: ImageProxy, rotation: Int, face: Face): Embedding? {
        val planes = imageProxy.planes
        // The SDK requires YUV_420_888 (see FaceSession.analyzer); a host that configured
        // RGBA_8888 output still works via the slower Bitmap path rather than failing.
        if (imageProxy.format != ImageFormat.YUV_420_888 || planes.size < 3) {
            return embedPrimaryBitmap(imageProxy, rotation, face)
        }

        val box = face.boundingBox
        val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val outSize = engine.inputSize
        // ML Kit's box and landmarks are upright; the matrix maps back into the raw frame.
        AffineWarp.buildInverseAffine(
            rawWidth = imageProxy.width,
            rawHeight = imageProxy.height,
            rotationDegrees = rotation,
            boxLeft = box.left.toFloat(),
            boxTop = box.top.toFloat(),
            boxRight = box.right.toFloat(),
            boxBottom = box.bottom.toFloat(),
            leftEyeX = leftEye?.x ?: Float.NaN,
            leftEyeY = leftEye?.y ?: Float.NaN,
            rightEyeX = rightEye?.x ?: Float.NaN,
            rightEyeY = rightEye?.y ?: Float.NaN,
            outSize = outSize,
            out = inverseAffine,
        ) ?: return null

        val y = planes[0]
        val u = planes[1]
        val v = planes[2]
        // The warp writes straight into the interpreter's input buffer, under the engine lock.
        return engine.embedPreprocessed { input ->
            val start = System.nanoTime()
            val rc = if (nativePreprocessing) {
                NativePreprocessor.nativeWarpYuvToTensor(
                    y.buffer, u.buffer, v.buffer,
                    y.rowStride, u.rowStride, u.pixelStride,
                    imageProxy.width, imageProxy.height,
                    inverseAffine, outSize, input, FaceEmbedder.MEAN, FaceEmbedder.STD,
                )
            } else {
                AffineWarp.warpYuvToTensor(
                    y.buffer, u.buffer, v.buffer,
                    y.rowStride, u.rowStride, u.pixelStride,
                    imageProxy.width, imageProxy.height,
                    inverseAffine, outSize, input, FaceEmbedder.MEAN, FaceEmbedder.STD,
                )
            }
            lastPreprocessNs = System.nanoTime() - start
            if (rc != AffineWarp.OK && !warpErrorLogged) {
                // Same frame layout every frame, so one log line is enough; the frame is skipped.
                warpErrorLogged = true
                Log.w(TAG, "YUV warp failed with code $rc (native=$nativePreprocessing); skipping embedding")
            }
            rc == AffineWarp.OK
        }
    }

    /** Legacy path for non-YUV analyzer output: full-frame Bitmap, rotate, align, embed. */
    private fun embedPrimaryBitmap(imageProxy: ImageProxy, rotation: Int, face: Face): Embedding? =
        uprightBitmap(imageProxy.toBitmap(), rotation).let { upright ->
            try {
                val crop = FaceAligner.alignAndCrop(
                    source = upright,
                    box = face.boundingBox,
                    leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position,
                    rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position,
                ) ?: return@let null
                try {
                    engine.embed(crop)
                } finally {
                    crop.recycle()
                }
            } finally {
                upright.recycle() // full frames are large; free native memory immediately
            }
        }

    /** toBitmap() yields the sensor-oriented frame; rotate so it matches ML Kit's upright coords. */
    private fun uprightBitmap(raw: Bitmap, rotation: Int): Bitmap {
        if (rotation == 0) return raw
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also {
            if (it !== raw) raw.recycle()
        }
    }

    /** Exponential moving average: stable readout without keeping a window of timestamps. */
    private fun updateFps(): Float {
        val now = SystemClock.elapsedRealtime()
        if (lastFrameMs != 0L) {
            val dt = now - lastFrameMs
            if (dt > 0) {
                val instant = 1000f / dt
                fps = if (fps == 0f) instant else fps * (1 - FPS_ALPHA) + instant * FPS_ALPHA
            }
        }
        lastFrameMs = now
        return fps
    }

    /** Idempotent. Frames delivered afterwards are closed immediately without processing. */
    override fun close() {
        if (closed) return
        closed = true
        detector.close()
    }

    private companion object {
        const val TAG = "FaceAnalyzer"
        const val MIN_FACE_FRACTION = 0.2f
        const val FPS_ALPHA = 0.1f
    }
}

/** Maps an ML Kit face to the library-free signals the liveness state machine consumes. */
internal fun Face.toSignals(): FaceSignals = FaceSignals(
    leftEyeOpen = leftEyeOpenProbability,
    rightEyeOpen = rightEyeOpenProbability,
    smiling = smilingProbability,
    yaw = headEulerAngleY,
    pitch = headEulerAngleX,
    roll = headEulerAngleZ,
)
