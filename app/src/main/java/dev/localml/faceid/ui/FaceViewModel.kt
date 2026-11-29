package dev.localml.faceid.ui

import android.app.Application
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.localml.faceid.sdk.FaceId
import dev.localml.faceid.sdk.FaceIdClient
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceIdException
import dev.localml.faceid.sdk.FaceResult
import dev.localml.faceid.sdk.FaceSession
import dev.localml.faceid.sdk.FrameInfo
import dev.localml.faceid.sdk.RuntimeInfo
import dev.localml.faceid.sdk.SessionState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------------------------
// UI state (immutable; the only thing Composables observe)
// ---------------------------------------------------------------------------------------------

enum class Mode { Home, Enroll, Verify }

sealed interface ModelStatus {
    data object Loading : ModelStatus
    data class Ready(val info: RuntimeInfo) : ModelStatus
    /** [FaceIdError.ModelNotFound] means the .tflite asset is not bundled (it is not checked into git). */
    data class Error(val error: FaceIdError) : ModelStatus
}

data class UiState(
    val mode: Mode = Mode.Home,
    val model: ModelStatus = ModelStatus.Loading,
    val enrolled: List<String> = emptyList(),
    /** State of the active SDK session, or null on Home. */
    val session: SessionState? = null,
    /** Latest frame from the session: drives the overlay and the perf HUD. */
    val frame: FrameInfo? = null,
    /** Name being enrolled (Enroll mode). */
    val enrollingUser: String? = null,
    /** Last known enrollment progress, kept while the SDK reports Searching (face lost). */
    val samplesCollected: Int = 0,
    /** Samples required for enrollment ([dev.localml.faceid.sdk.FaceIdConfig.enrollmentSamples]). */
    val samplesTotal: Int = 0,
    /** One-shot status line shown on Home (e.g. "Enrolled Alice"). */
    val message: String? = null,
) {
    val modelReady: Boolean get() = model is ModelStatus.Ready
}

/**
 * Demo-app glue on top of the `:faceid-sdk` public API: creates the client, starts / cancels
 * sessions and folds their `state` / `frames` flows into one [UiState].
 *
 * All biometric logic (liveness, matching, template storage) lives in the SDK; this class only
 * decides what to show. It lives in a ViewModel so the model load and the client survive rotation.
 */
class FaceViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var client: FaceIdClient? = null
    private var session: FaceSession? = null
    private var sessionJob: Job? = null

    private val forwarding = ForwardingAnalyzer()

    /**
     * Stable analyzer for the camera Composable to bind once. It forwards frames to the current
     * session's [FaceSession.analyzer] (or drops them between sessions), so starting a new session
     * (e.g. Retry) does not rebind CameraX and restart the camera pipeline.
     */
    val analyzer: ImageAnalysis.Analyzer get() = forwarding

    init {
        viewModelScope.launch {
            // FaceId.create loads the model on Dispatchers.Default; if the ViewModel is cleared
            // meanwhile, the SDK closes the half-built client itself.
            val status = try {
                val created = FaceId.create(getApplication())
                client = created
                ModelStatus.Ready(created.runtimeInfo)
            } catch (e: FaceIdException) {
                ModelStatus.Error(e.error)
            }
            _state.update { it.copy(model = status) }
            refreshEnrolled()
        }
    }

    // -----------------------------------------------------------------------------------------
    // Actions (main thread)
    // -----------------------------------------------------------------------------------------

    fun startEnroll(name: String) {
        val trimmed = name.trim()
        val c = client ?: return
        if (trimmed.isEmpty()) return
        attach(c.startEnrollment(trimmed), Mode.Enroll, enrollingUser = trimmed)
    }

    fun startVerify() {
        val c = client ?: return
        if (_state.value.enrolled.isEmpty()) return
        attach(c.startVerification(userId = null), Mode.Verify) // 1:N identification
    }

    fun retry() = startVerify()

    fun cancel() {
        val s = detach()
        s?.cancel()
        _state.update { it.copy(mode = Mode.Home, session = null, frame = null, enrollingUser = null) }
    }

    fun delete(name: String) {
        val c = client ?: return
        viewModelScope.launch {
            try {
                c.templates.delete(name)
            } catch (e: FaceIdException) {
                _state.update { it.copy(message = "Delete failed: ${e.error.message}") }
            }
            refreshEnrolled()
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    // -----------------------------------------------------------------------------------------
    // Session plumbing
    // -----------------------------------------------------------------------------------------

    private fun attach(newSession: FaceSession, mode: Mode, enrollingUser: String? = null) {
        detach() // the SDK cancels the previous session itself when a new one starts
        session = newSession
        forwarding.delegate = newSession.analyzer
        _state.update {
            it.copy(
                mode = mode,
                session = newSession.state.value,
                frame = null,
                enrollingUser = enrollingUser,
                samplesCollected = 0,
                samplesTotal = client?.config?.enrollmentSamples ?: 0,
                message = null,
            )
        }
        sessionJob = viewModelScope.launch {
            launch { newSession.frames.collect { f -> _state.update { it.copy(frame = f) } } }
            newSession.state.collect(::onSessionState)
        }
    }

    /** Stops observing the current session and returns it. */
    private fun detach(): FaceSession? {
        sessionJob?.cancel()
        sessionJob = null
        forwarding.delegate = null
        return session.also { session = null }
    }

    private fun onSessionState(s: SessionState) {
        _state.update {
            it.copy(
                session = s,
                samplesCollected = (s as? SessionState.Capturing)?.collected ?: it.samplesCollected,
            )
        }
        if (_state.value.mode != Mode.Enroll) return // verification results stay on screen
        when (s) {
            is SessionState.Completed -> {
                val enrolled = s.result as? FaceResult.Enrolled
                // finishEnrollment cancels this collector's job, so refresh in a fresh coroutine.
                finishEnrollment("Enrolled ${enrolled?.userId.orEmpty()}")
                viewModelScope.launch { refreshEnrolled() }
            }
            is SessionState.Failed -> finishEnrollment("Enrollment failed: ${s.error.message}")
            else -> Unit
        }
    }

    private fun finishEnrollment(message: String) {
        detach()
        _state.update {
            it.copy(mode = Mode.Home, session = null, frame = null, enrollingUser = null, message = message)
        }
    }

    private suspend fun refreshEnrolled() {
        val c = client ?: return
        try {
            val ids = c.templates.userIds()
            _state.update { it.copy(enrolled = ids) }
        } catch (e: FaceIdException) {
            _state.update { it.copy(message = "Could not read templates: ${e.error.message}") }
        }
    }

    /** The camera is unbound by the Composable first; closing the client also cancels any session. */
    override fun onCleared() {
        detach()
        client?.close()
        client = null
    }

    /**
     * Forwards frames to whichever session analyzer is current. Between sessions frames are
     * closed immediately, because an [ImageProxy] that is never closed stalls CameraX.
     */
    private class ForwardingAnalyzer : ImageAnalysis.Analyzer {
        @Volatile var delegate: ImageAnalysis.Analyzer? = null

        override fun analyze(image: ImageProxy) {
            val target = delegate
            if (target != null) target.analyze(image) else image.close()
        }
    }
}
