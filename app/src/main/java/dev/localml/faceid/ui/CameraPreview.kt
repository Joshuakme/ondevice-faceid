package dev.localml.faceid.ui

import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors

private const val TAG = "CameraPreview"

/**
 * Front-camera preview with an attached [ImageAnalysis] use case. The app owns the camera; the
 * face SDK only supplies an [ImageAnalysis.Analyzer].
 *
 * [analyzer] is a binding key: passing a different instance rebinds the camera. The demo passes
 * the ViewModel's stable forwarding analyzer (which points at the current `FaceSession.analyzer`),
 * so a new session does not restart the camera; passing `session.analyzer` directly would also
 * work, at the cost of a rebind (brief preview flicker) per session.
 *
 * The analyzer runs on a dedicated single-thread executor, as the SDK requires: frames are
 * processed in order and backpressure comes from `STRATEGY_KEEP_ONLY_LATEST`.
 *
 * Alignment with [FaceOverlay]:
 * - `FILL_CENTER` is the scale type `CoordinateMapper.toView` assumes (centre-crop).
 * - `COMPATIBLE` uses a TextureView, which lives in the normal view hierarchy, so Compose
 *   content drawn on top composites predictably (SurfaceView punches a separate window layer).
 * - Preview and analysis both request 4:3, so they see the same field of view and analysis
 *   coordinates map onto the preview without an extra crop.
 *
 * Lifecycle: binding is tied to [LocalLifecycleOwner], so CameraX stops the camera automatically
 * on ON_STOP and restarts it on ON_START. Leaving composition unbinds and shuts down the analysis
 * executor.
 */
@Composable
fun CameraPreview(
    analyzer: ImageAnalysis.Analyzer,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    DisposableEffect(lifecycleOwner, analyzer) {
        // One dedicated thread: analysis never blocks Main, and frames are processed strictly in
        // order, so the analyzer itself needs no internal synchronisation.
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var disposed = false

        // 640x480 is plenty for face detection + a 112/160 px embedding crop. Fewer pixels means
        // less YUV->RGB conversion and faster detection, i.e. higher FPS and less heat/battery.
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                )
            )
            .build()

        // The listener runs on Main, as does onDispose, so `disposed`/`provider` need no locking.
        providerFuture.addListener({
            if (disposed) return@addListener
            val cameraProvider = providerFuture.get().also { provider = it }

            val preview = Preview.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .build()
                )
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                // Drop stale frames instead of queueing them: latency stays bounded even when
                // inference is slower than the camera frame rate.
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
                .also { it.setAnalyzer(analysisExecutor, analyzer) }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    analysis,
                )
            } catch (e: Exception) {
                // e.g. no front camera (some emulators) or camera in use by another app.
                Log.e(TAG, "Camera bind failed", e)
            }
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            disposed = true
            provider?.unbindAll()
            // In-flight analyze() finishes; no new frames are delivered after unbind.
            analysisExecutor.shutdown()
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}
