package dev.localml.faceid.sdk.internal.ml

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import dev.localml.faceid.sdk.Acceleration
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.min

/**
 * Turns an aligned face crop into a fixed-length, L2-normalized identity embedding using a
 * TFLite model (MobileFaceNet by default) running entirely on-device.
 *
 * Design notes:
 * - **Zero-copy model load**: the `.tflite` asset is stored uncompressed (see `noCompress` in
 *   Gradle) and memory-mapped straight out of the APK, so the weights are paged in lazily by the
 *   kernel instead of being copied onto the Java heap.
 * - **GPU first, CPU fallback**: the GPU delegate is only attempted on devices TFLite's
 *   [CompatibilityList] allow-lists; any failure during delegate/interpreter creation falls back
 *   to the CPU path (multi-threaded + XNNPACK), so the app never crashes on an odd GPU driver.
 * - **No per-frame allocation**: input buffer, pixel array and output array are allocated once.
 *   At camera frame rates, per-call allocations would cause GC pauses and visible jank.
 * - **Model-agnostic shapes**: input H/W and embedding size are read from the tensors, so a
 *   different face model (e.g. 128-d vs 192-d) can be dropped in without code changes.
 *
 * **Threading**: [Interpreter] is NOT thread-safe, and neither are the shared buffers here.
 * Callers must serialize [embed] / [close] externally (the SDK does so in `LockedEmbedder`).
 *
 * @param acceleration [Acceleration.AUTO] tries the GPU delegate only on allow-listed devices;
 *   [Acceleration.GPU] tries it everywhere (still falling back to CPU if creation fails);
 *   [Acceleration.CPU] never touches the GPU.
 */
internal class FaceEmbedder(
    context: Context,
    modelAsset: String,
    acceleration: Acceleration = Acceleration.AUTO,
) : Closeable {

    private val interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null

    /** Human-readable name of the execution backend actually in use ("GPU" or "CPU xN"). */
    val backend: String

    /** Dimension of the embedding vector produced by the model. */
    val embeddingSize: Int

    /** Wall-clock duration of the most recent [Interpreter.run] call, in milliseconds. */
    var lastInferenceMs: Long = 0L
        private set

    private val inputWidth: Int
    private val inputHeight: Int
    private val inputBuffer: ByteBuffer
    private val pixels: IntArray
    private val output: Array<FloatArray>

    init {
        val model = loadModel(context, modelAsset)
        val (interp, name) = createInterpreter(model, acceleration)
        interpreter = interp
        backend = name

        // Some exported MobileFaceNet graphs have a fixed batch of 2; force batch=1 so a single
        // face costs a single forward pass.
        val inShape = interpreter.getInputTensor(0).shape()
        if (inShape[0] != 1) {
            interpreter.resizeInput(0, intArrayOf(1, inShape[1], inShape[2], inShape[3]))
            interpreter.allocateTensors()
        }
        val inputTensor = interpreter.getInputTensor(0)
        require(inputTensor.dataType() == DataType.FLOAT32) {
            "Expected float32 input, got ${inputTensor.dataType()} (quantized models need different preprocessing)"
        }
        val shape = inputTensor.shape() // [1, H, W, 3] (NHWC)
        inputHeight = shape[1]
        inputWidth = shape[2]

        val outShape = interpreter.getOutputTensor(0).shape() // [1, D]
        embeddingSize = outShape[outShape.size - 1]

        inputBuffer = ByteBuffer
            .allocateDirect(4 * inputWidth * inputHeight * 3) // direct: TFLite reads it without a copy
            .order(ByteOrder.nativeOrder())
        pixels = IntArray(inputWidth * inputHeight)
        output = Array(1) { FloatArray(embeddingSize) }
        Log.i(TAG, "Loaded $modelAsset on $backend, input=${inputWidth}x$inputHeight, dim=$embeddingSize")
    }

    /**
     * Computes the L2-normalized embedding for an aligned face crop. The bitmap is rescaled to
     * the model's input size if needed. Not thread-safe (see class docs).
     *
     * @return a fresh array the caller may keep; internal buffers are never exposed.
     */
    fun embed(face: Bitmap): FloatArray {
        val scaled = if (face.width == inputWidth && face.height == inputHeight) face
        else Bitmap.createScaledBitmap(face, inputWidth, inputHeight, true)

        scaled.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        if (scaled !== face) scaled.recycle()

        // MobileFaceNet was trained on RGB in roughly [-1, 1]: (x - 127.5) / 128.
        inputBuffer.rewind()
        for (p in pixels) {
            inputBuffer.putFloat(((p shr 16 and 0xFF) - MEAN) / STD)
            inputBuffer.putFloat(((p shr 8 and 0xFF) - MEAN) / STD)
            inputBuffer.putFloat(((p and 0xFF) - MEAN) / STD)
        }
        return runInference()
    }

    /** Side of the model's square input (112 for MobileFaceNet); the camera warp renders at this size. */
    val inputSize: Int get() = inputWidth

    /**
     * Runs inference on an input tensor written in place by [fill], the zero-copy camera path:
     * the fused YUV warp (native or Kotlin) renders the face straight into the preallocated
     * direct input buffer, so no Bitmap or intermediate array exists at any point.
     *
     * [fill] receives the buffer (native byte order, position 0, `inputSize^2 * 3` floats, RGB
     * HWC) and must not retain it; returning false skips inference and yields null. Not
     * thread-safe (see class docs): the buffer is shared state, so callers serialize via
     * `LockedEmbedder`, which also guarantees [fill] runs while nobody else can touch it.
     */
    fun embedPreprocessed(fill: (ByteBuffer) -> Boolean): FloatArray? {
        check(inputWidth == inputHeight) { "Preprocessed path needs a square model input, got ${inputWidth}x$inputHeight" }
        inputBuffer.rewind()
        if (!fill(inputBuffer)) return null
        return runInference()
    }

    private fun runInference(): FloatArray {
        inputBuffer.rewind()
        val start = SystemClock.elapsedRealtime()
        interpreter.run(inputBuffer, output)
        lastInferenceMs = SystemClock.elapsedRealtime() - start
        return VectorMath.l2Normalize(output[0]) // copies, so the reused output buffer never leaks out
    }

    override fun close() {
        interpreter.close()
        gpuDelegate?.close()
        gpuDelegate = null
    }

    private fun createInterpreter(model: MappedByteBuffer, acceleration: Acceleration): Pair<Interpreter, String> {
        if (acceleration != Acceleration.CPU) {
            var delegate: GpuDelegate? = null
            try {
                val compatList = CompatibilityList()
                val supported = compatList.isDelegateSupportedOnThisDevice
                if (supported || acceleration == Acceleration.GPU) {
                    delegate = if (supported) GpuDelegate(compatList.bestOptionsForThisDevice) else GpuDelegate()
                    val options = Interpreter.Options().addDelegate(delegate)
                    val interp = Interpreter(model, options)
                    gpuDelegate = delegate
                    return interp to "GPU"
                }
            } catch (t: Throwable) {
                // Driver bugs / unsupported ops surface here (sometimes as Errors from native code).
                Log.w(TAG, "GPU delegate unavailable, falling back to CPU", t)
                delegate?.close()
            }
        }
        val threads = min(4, Runtime.getRuntime().availableProcessors())
        val options = Interpreter.Options()
            .setNumThreads(threads)
            .setUseXNNPACK(true) // optimized float kernels for ARM NEON
        return Interpreter(model, options) to "CPU x$threads"
    }

    companion object {
        private const val TAG = "FaceEmbedder"
        /** MobileFaceNet input normalization: RGB in roughly [-1, 1] via (x - MEAN) / STD. */
        const val MEAN: Float = 127.5f
        const val STD: Float = 128f

        private fun loadModel(context: Context, asset: String): MappedByteBuffer =
            context.assets.openFd(asset).use { fd ->
                FileInputStream(fd.fileDescriptor).use { stream ->
                    // The mapping stays valid after the channel is closed.
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
    }
}
