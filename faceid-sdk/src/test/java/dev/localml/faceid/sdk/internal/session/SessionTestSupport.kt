package dev.localml.faceid.sdk.internal.session

import android.graphics.Bitmap
import android.graphics.Rect
import dev.localml.faceid.sdk.FaceIdConfig
import dev.localml.faceid.sdk.internal.camera.AnalysisResult
import dev.localml.faceid.sdk.internal.camera.DetectedFace
import dev.localml.faceid.sdk.internal.ml.Embedding
import dev.localml.faceid.sdk.internal.ml.EmbeddingEngine
import dev.localml.faceid.sdk.internal.ml.FaceSignals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.nio.ByteBuffer

/**
 * In-memory [SessionHost]. `Dispatchers.Unconfined` + non-suspending fakes make background work
 * run synchronously, so state-machine tests need no coroutine test library.
 */
internal class FakeHost(
    override val config: FaceIdConfig = FaceIdConfig(enrollmentSamples = 2, verificationProbes = 2),
    var gallery: Map<String, FloatArray> = emptyMap(),
) : SessionHost {
    val saved = mutableMapOf<String, FloatArray>()

    override val engine: EmbeddingEngine = object : EmbeddingEngine {
        override val backend: String = "TEST"
        override val inputSize: Int = 112
        override fun embed(face: Bitmap): Embedding? = null
        override fun embedPreprocessed(fill: (ByteBuffer) -> Boolean): Embedding? = null
    }
    override val nativePreprocessing: Boolean = false
    override val scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)

    override suspend fun loadGallery(): Map<String, FloatArray> = gallery
    override suspend fun saveTemplate(userId: String, template: FloatArray) {
        saved[userId] = template
    }
}

internal fun face(
    trackingId: Int? = 1,
    embedding: FloatArray? = null,
    smile: Float = 0.1f,
    yaw: Float = 0f,
) = DetectedFace(
    boundingBox = Rect(), // android.graphics stubs return defaults in JVM tests
    trackingId = trackingId,
    signals = FaceSignals(leftEyeOpen = 0.9f, rightEyeOpen = 0.9f, smiling = smile, yaw = yaw, pitch = 0f, roll = 0f),
    embedding = embedding,
)

internal fun frame(timestampMs: Long, vararg faces: DetectedFace) = AnalysisResult(
    imageWidth = 480,
    imageHeight = 640,
    faces = faces.toList(),
    fps = 30f,
    detectMs = 5,
    embedMs = 0,
    preprocessMs = 0,
    backend = "TEST",
    timestampMs = timestampMs,
)
