package dev.localml.faceid.sdk.internal

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import dev.localml.faceid.sdk.FaceId
import dev.localml.faceid.sdk.FaceIdClient
import dev.localml.faceid.sdk.FaceIdConfig
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceIdException
import dev.localml.faceid.sdk.FaceSession
import dev.localml.faceid.sdk.FaceTemplate
import dev.localml.faceid.sdk.Preprocessing
import dev.localml.faceid.sdk.RuntimeInfo
import dev.localml.faceid.sdk.TemplateStore
import dev.localml.faceid.sdk.internal.data.FaceRepository
import dev.localml.faceid.sdk.internal.ml.FaceEmbedder
import dev.localml.faceid.sdk.internal.ml.FaceMatcher
import dev.localml.faceid.sdk.internal.ml.LivenessChecker
import dev.localml.faceid.sdk.internal.ml.LockedEmbedder
import dev.localml.faceid.sdk.internal.nativebridge.NativePreprocessor
import dev.localml.faceid.sdk.internal.session.BaseSession
import dev.localml.faceid.sdk.internal.session.EnrollmentSession
import dev.localml.faceid.sdk.internal.session.SessionHost
import dev.localml.faceid.sdk.internal.session.VerificationSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Default [FaceIdClient]. Owns exactly one model ([LockedEmbedder]) and one encrypted
 * [FaceRepository], shared by all sessions it creates; at most one session is active at a time.
 */
internal class FaceIdClientImpl private constructor(
    context: Context,
    override val config: FaceIdConfig,
    override val engine: LockedEmbedder,
    override val nativePreprocessing: Boolean,
) : FaceIdClient, SessionHost {

    private val repository = FaceRepository(context)
    private val stillImage = StillImageExtractor(engine)

    override val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val runtimeInfo: RuntimeInfo = RuntimeInfo(
        backend = engine.backend,
        embeddingSize = engine.embeddingSize,
        modelAssetPath = config.modelAssetPath,
        sdkVersion = FaceId.VERSION,
        preprocessing = if (nativePreprocessing) "native C++" else "Kotlin",
    )

    override val templates: TemplateStore = TemplateStoreImpl(repository)

    private val sessionLock = Any()
    private var active: BaseSession? = null // guarded by sessionLock
    private var closed = false              // guarded by sessionLock

    override fun startEnrollment(userId: String): FaceSession {
        require(userId.isNotBlank()) { "userId must not be blank" }
        return activate(EnrollmentSession(this, userId))
    }

    override fun startVerification(userId: String?): FaceSession {
        require(userId == null || userId.isNotBlank()) { "userId must not be blank" }
        val challenges = LivenessChecker.randomChallenges(config.livenessChallengeCount)
        return activate(VerificationSession(this, userId, challenges))
    }

    private fun activate(session: BaseSession): FaceSession {
        synchronized(sessionLock) {
            check(!closed) { "FaceIdClient is closed" }
            active?.cancel() // one inference path: the previous session ends with Cancelled
            active = session
            session.start()
        }
        return session
    }

    override suspend fun extractTemplate(bitmap: Bitmap): FaceTemplate {
        synchronized(sessionLock) { check(!closed) { "FaceIdClient is closed" } }
        return withContext(Dispatchers.Default) {
            try {
                FaceTemplate(stillImage.extract(bitmap))
            } catch (e: FaceIdException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw FaceIdException(FaceIdError.Internal(e))
            }
        }
    }

    override fun compare(a: FaceTemplate, b: FaceTemplate): Float {
        require(a.dimension == b.dimension) {
            "Template dimensions differ (${a.dimension} vs ${b.dimension}); were they produced by the same model?"
        }
        return FaceMatcher.cosine(a.vector, b.vector)
    }

    override suspend fun loadGallery(): Map<String, FloatArray> =
        withContext(Dispatchers.IO) { repository.all() }

    override suspend fun saveTemplate(userId: String, template: FloatArray): Unit =
        withContext(Dispatchers.IO) { repository.save(userId, template) }

    override fun close() {
        synchronized(sessionLock) {
            if (closed) return
            closed = true
            active?.cancel()
            active = null
        }
        scope.cancel()
        // Takes the inference lock: waits for an in-flight embed() instead of freeing native memory under it.
        engine.close()
    }

    companion object {
        suspend fun create(context: Context, config: FaceIdConfig): FaceIdClient {
            // Model loading is a blocking native call that cannot be interrupted anyway; run it to
            // completion, then honour cancellation and close what we built so nothing leaks
            // (e.g. a ViewModel cleared while the model was loading).
            val (engine, native) = withContext(Dispatchers.Default + NonCancellable) {
                // Resolved here, off the main thread: System.loadLibrary does file I/O.
                loadEngine(context, config) to resolveNativePreprocessing(config.preprocessing)
            }
            try {
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                engine.close()
                throw e
            }
            return FaceIdClientImpl(context, config, engine, native)
        }

        private fun resolveNativePreprocessing(preference: Preprocessing): Boolean = when (preference) {
            Preprocessing.KOTLIN -> false
            Preprocessing.AUTO -> NativePreprocessor.isAvailable
            Preprocessing.NATIVE -> NativePreprocessor.isAvailable.also {
                if (!it) Log.w(TAG, "Preprocessing.NATIVE requested but libfaceid_native is unavailable; using Kotlin")
            }
        }

        private const val TAG = "FaceIdClient"

        private fun loadEngine(context: Context, config: FaceIdConfig): LockedEmbedder {
            val path = config.modelAssetPath
            try {
                // open() (unlike openFd) also works for compressed assets, so "missing" and
                // "present but not memory-mappable" are reported as different errors.
                context.assets.open(path).close()
            } catch (e: IOException) {
                throw FaceIdException(FaceIdError.ModelNotFound)
            }
            return try {
                LockedEmbedder(FaceEmbedder(context, path, config.acceleration))
            } catch (t: Throwable) {
                // Includes native errors (UnsatisfiedLinkError, delegate crashes surfaced as Errors).
                throw FaceIdException(FaceIdError.ModelLoadFailed(t))
            }
        }
    }
}
