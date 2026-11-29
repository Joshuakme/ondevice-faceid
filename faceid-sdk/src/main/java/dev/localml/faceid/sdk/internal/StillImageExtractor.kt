package dev.localml.faceid.sdk.internal

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceIdException
import dev.localml.faceid.sdk.internal.ml.EmbeddingEngine
import dev.localml.faceid.sdk.internal.ml.FaceAligner

/**
 * Still-image path (e.g. ID-document photo): detect -> align -> embed, with the same alignment
 * and model as the camera path so templates are comparable.
 *
 * Uses a short-lived detector in ACCURATE mode: latency does not matter for a single image, and
 * the camera detector (FAST mode, tracking enabled) must not be shared across threads.
 * Blocking; call off the main thread.
 */
internal class StillImageExtractor(private val engine: EmbeddingEngine) {

    fun extract(bitmap: Bitmap): FloatArray {
        // Hardware bitmaps cannot be read pixel-by-pixel; copy to a software config first.
        val source = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .build()
        )
        try {
            val faces = Tasks.await(detector.process(InputImage.fromBitmap(source, 0)))
            val face = when (faces.size) {
                0 -> throw FaceIdException(FaceIdError.NoFaceInImage)
                1 -> faces[0]
                else -> throw FaceIdException(FaceIdError.MultipleFaces)
            }
            val crop = FaceAligner.alignAndCrop(
                source = source,
                box = face.boundingBox,
                leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position,
                rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position,
            ) ?: throw FaceIdException(FaceIdError.NoFaceInImage)
            try {
                val embedding = engine.embed(crop) ?: throw IllegalStateException("FaceIdClient is closed")
                return embedding.vector
            } finally {
                crop.recycle()
            }
        } finally {
            detector.close()
            if (source !== bitmap) source.recycle()
        }
    }
}
