package dev.localml.faceid.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.camera.core.ImageAnalysis
import dev.localml.faceid.sdk.Challenge
import dev.localml.faceid.sdk.FaceBox
import dev.localml.faceid.sdk.FaceId
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceResult
import dev.localml.faceid.sdk.FrameInfo
import dev.localml.faceid.sdk.Guidance
import dev.localml.faceid.sdk.SessionState
import dev.localml.faceid.ui.theme.Palette

/**
 * Root Composable: gates everything behind the camera permission, then switches on [Mode].
 * `collectAsStateWithLifecycle` stops collecting while the app is backgrounded, so per-frame
 * state updates don't trigger recompositions nobody can see.
 */
@Composable
fun App(vm: FaceViewModel = viewModel()) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var askedOnce by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        askedOnce = true
    }
    // Re-check on resume: the user may have granted the permission from system Settings.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }
    LaunchedEffect(Unit) {
        if (!granted && !askedOnce) launcher.launch(Manifest.permission.CAMERA)
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (!granted) {
            PermissionRationale(
                deniedBefore = askedOnce,
                onRequest = { launcher.launch(Manifest.permission.CAMERA) },
            )
        } else {
            CameraGatedContent(vm)
        }
    }
}

@Composable
private fun CameraGatedContent(vm: FaceViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    when (state.mode) {
        Mode.Home -> HomeScreen(
            state = state,
            onEnroll = vm::startEnroll,
            onVerify = vm::startVerify,
            onDelete = vm::delete,
            onDismissMessage = vm::dismissMessage,
        )
        Mode.Enroll -> {
            BackHandler(onBack = vm::cancel)
            EnrollScreen(state, vm.analyzer, onCancel = vm::cancel)
        }
        Mode.Verify -> {
            BackHandler(onBack = vm::cancel)
            VerifyScreen(state, vm.analyzer, onRetry = vm::retry, onDone = vm::cancel)
        }
    }
}

// -------------------------------------------------------------------------------------------------
// Permission
// -------------------------------------------------------------------------------------------------

@Composable
private fun PermissionRationale(deniedBefore: Boolean, onRequest: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Camera access needed", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "Face enrollment and verification run entirely on this device. Camera frames are " +
                "processed in memory and never stored or transmitted (the app has no INTERNET permission).",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequest) { Text("Grant camera access") }
        if (deniedBefore) {
            // After "Don't ask again" the system dialog no longer shows; Settings is the only path.
            TextButton(onClick = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }) { Text("Open app settings") }
        }
    }
}

// -------------------------------------------------------------------------------------------------
// Home
// -------------------------------------------------------------------------------------------------

@Composable
private fun HomeScreen(
    state: UiState,
    onEnroll: (String) -> Unit,
    onVerify: () -> Unit,
    onDelete: (String) -> Unit,
    onDismissMessage: () -> Unit,
) {
    var showEnrollDialog by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by rememberSaveable { mutableStateOf<String?>(null) }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = padding.calculateTopPadding() + 16.dp,
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Local Face ID", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text(
                    "On-device recognition + active liveness",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SdkLabel(state.model)
            }
            item { ModelStatusCard(state.model) }
            state.message?.let { msg ->
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(msg, Modifier.weight(1f))
                            TextButton(onClick = onDismissMessage) { Text("OK") }
                        }
                    }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { showEnrollDialog = true },
                        enabled = state.modelReady,
                        modifier = Modifier.weight(1f).height(52.dp),
                    ) { Text("Enroll") }
                    OutlinedButton(
                        onClick = onVerify,
                        enabled = state.modelReady && state.enrolled.isNotEmpty(),
                        modifier = Modifier.weight(1f).height(52.dp),
                    ) { Text("Verify") }
                }
            }
            item {
                Text(
                    "Enrolled (${state.enrolled.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            if (state.enrolled.isEmpty()) {
                item {
                    Text("No one enrolled yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                item {
                    Card {
                        state.enrolled.forEachIndexed { i, name ->
                            if (i > 0) HorizontalDivider()
                            Row(
                                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Avatar(name)
                                Spacer(Modifier.width(12.dp))
                                Text(name, Modifier.weight(1f))
                                TextButton(onClick = { pendingDelete = name }) {
                                    Text("Delete", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    "Privacy: no INTERNET permission. Face templates (embeddings, not images) are " +
                        "AES-GCM encrypted with a key held in the Android Keystore.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }

    if (showEnrollDialog) {
        EnrollNameDialog(
            existing = state.enrolled,
            onConfirm = { name ->
                showEnrollDialog = false
                onEnroll(name)
            },
            onDismiss = { showEnrollDialog = false },
        )
    }
    pendingDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete $name?") },
            text = { Text("Their encrypted face template will be removed from this device.") },
            confirmButton = {
                TextButton(onClick = { onDelete(name); pendingDelete = null }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Avatar(name: String) {
    Box(
        Modifier.size(32.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.take(1).uppercase(),
            color = MaterialTheme.colorScheme.onPrimary,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** "SDK v1.0.0 · GPU": which SDK build and inference backend the demo is running on. */
@Composable
private fun SdkLabel(status: ModelStatus) {
    val backend = (status as? ModelStatus.Ready)?.info?.backend ?: "–"
    Text(
        "SDK v${FaceId.VERSION} · $backend",
        style = MaterialTheme.typography.labelSmall,
        color = Palette.Gold,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun ModelStatusCard(status: ModelStatus) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Embedding model", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(6.dp))
            when (status) {
                ModelStatus.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Loading…")
                }
                is ModelStatus.Ready -> Text(
                    "Ready · backend ${status.info.backend} · ${status.info.embeddingSize}-d",
                    color = Palette.Success,
                )
                is ModelStatus.Error -> if (status.error == FaceIdError.ModelNotFound) {
                    Text("Model file not found in assets.", color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Run scripts/download_model.ps1 from the project root, then rebuild and reinstall.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(status.error.message, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun EnrollNameDialog(
    existing: List<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    val trimmed = name.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enroll a person") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(32) },
                    label = { Text("Name") },
                    singleLine = true,
                )
                if (trimmed in existing) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "This will replace the existing template.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(trimmed) }, enabled = trimmed.isNotEmpty()) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// -------------------------------------------------------------------------------------------------
// Camera screens
// -------------------------------------------------------------------------------------------------

/** Full-bleed camera + overlay, with [content] laid out inside the safe-drawing insets. */
@Composable
private fun CameraScaffold(
    analyzer: ImageAnalysis.Analyzer,
    frame: FrameInfo?,
    preprocessing: String?,
    label: (FaceBox) -> String? = { f -> f.trackingId?.let { "#$it" } },
    content: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        CameraPreview(analyzer = analyzer, modifier = Modifier.fillMaxSize())
        // Same size as the preview: CoordinateMapper assumes the canvas is the PreviewView.
        FaceOverlay(frame = frame, modifier = Modifier.fillMaxSize(), label = label)
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(16.dp),
        ) {
            Hud(frame, preprocessing)
            Spacer(Modifier.weight(1f))
            content()
        }
    }
}

@Composable
private fun EnrollScreen(state: UiState, analyzer: ImageAnalysis.Analyzer, onCancel: () -> Unit) {
    val session = state.session
    val capturing = session as? SessionState.Capturing
    CameraScaffold(analyzer, state.frame, state.preprocessingLabel) {
        BottomPanel {
            Text(
                "Enrolling ${state.enrollingUser.orEmpty()}",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            if (capturing != null && capturing.collected >= capturing.total) {
                Text("Saving encrypted template…")
            } else {
                val collected = state.samplesCollected
                val total = state.samplesTotal.coerceAtLeast(1)
                Text("$collected/$total samples")
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { collected / total.toFloat() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                val guidance = (session as? SessionState.Searching)?.guidance ?: Guidance.HOLD_STILL
                Text(guidance.text(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
    }
}

@Composable
private fun VerifyScreen(
    state: UiState,
    analyzer: ImageAnalysis.Analyzer,
    onRetry: () -> Unit,
    onDone: () -> Unit,
) {
    val session = state.session
    val verified = (session as? SessionState.Completed)?.result as? FaceResult.Verified
    val label: (FaceBox) -> String? = if (verified != null && verified.matched) {
        { _ -> "${verified.userId} ${"%.2f".format(verified.similarity)}" }
    } else {
        { f -> f.trackingId?.let { "#$it" } }
    }

    CameraScaffold(analyzer, state.frame, state.preprocessingLabel, label = label) {
        when (session) {
            is SessionState.Searching -> BottomPanel {
                Text("Look at the camera", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(session.guidance.text(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            }
            is SessionState.Liveness -> LivenessPanel(session.challenge, session.step, session.total, onCancel = onDone)
            SessionState.Matching -> BottomPanel {
                Text("Liveness passed", color = Palette.Success, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("Matching…", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is SessionState.Completed -> ResultCard(completedOutcome(session.result), onRetry = onRetry, onDone = onDone)
            is SessionState.Failed -> ResultCard(failedOutcome(session.error), onRetry = onRetry, onDone = onDone)
            is SessionState.Capturing, null -> Unit // Capturing is enrollment-only
        }
    }
}

@Composable
private fun LivenessPanel(challenge: Challenge, step: Int, total: Int, onCancel: () -> Unit) {
    BottomPanel {
        Text(
            challenge.prompt,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        StepIndicator(current = step, total = total)
        Spacer(Modifier.height(12.dp))
        OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
    }
}

/**
 * Dots for liveness challenges. Assumes [current] is the 1-based number of the challenge being
 * shown (so `current - 1` challenges are complete).
 */
@Composable
private fun StepIndicator(current: Int, total: Int) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(total) { i ->
                val color = when {
                    i < current - 1 -> Palette.Success
                    i == current - 1 -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.surfaceVariant
                }
                Box(Modifier.size(10.dp).clip(CircleShape).background(color))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "Step $current of $total",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Title / detail / success flag for the result card. */
private data class Outcome(val title: String, val detail: String, val success: Boolean)

private fun completedOutcome(result: FaceResult): Outcome = when (result) {
    is FaceResult.Verified -> if (result.matched) {
        Outcome("Verified: ${result.userId}", "Similarity ${"%.3f".format(result.similarity)}", true)
    } else {
        Outcome("Not matched", "Best similarity ${"%.3f".format(result.similarity)} (below threshold)", false)
    }
    is FaceResult.Enrolled -> Outcome("Enrolled ${result.userId}", "${result.samples} samples", true)
}

private fun failedOutcome(error: FaceIdError): Outcome = when (error) {
    FaceIdError.MultipleFaces -> Outcome("Liveness failed", "More than one face in frame", false)
    FaceIdError.FaceChanged -> Outcome("Liveness failed", "Face changed after the liveness check", false)
    FaceIdError.Timeout -> Outcome("Liveness failed", "Timed out, please try again", false)
    is FaceIdError.LivenessFailed -> Outcome("Liveness failed", error.reason, false)
    is FaceIdError.NotEnrolled -> Outcome("Nobody to verify", error.message, false)
    else -> Outcome("Verification failed", error.message, false)
}

@Composable
private fun ResultCard(outcome: Outcome, onRetry: () -> Unit, onDone: () -> Unit) {
    val color = if (outcome.success) Palette.Success else MaterialTheme.colorScheme.error
    BottomPanel {
        Text(outcome.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = color)
        Spacer(Modifier.height(6.dp))
        Text(outcome.detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onRetry, modifier = Modifier.weight(1f)) { Text("Retry") }
            Button(onClick = onDone, modifier = Modifier.weight(1f)) { Text("Done") }
        }
    }
}

private fun Guidance.text(): String = when (this) {
    Guidance.NO_FACE -> "No face detected"
    Guidance.MULTIPLE_FACES -> "Only one person in frame"
    Guidance.MOVE_CLOSER -> "Move closer"
    Guidance.LOOK_STRAIGHT -> "Look straight at the camera"
    Guidance.HOLD_STILL -> "Hold still, slowly turn your head slightly"
}

@Composable
private fun BottomPanel(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp)) { content() }
    }
}

// -------------------------------------------------------------------------------------------------
// HUD
// -------------------------------------------------------------------------------------------------

/** "native C++" / "Kotlin" once the client is loaded: which preprocessing path feeds the model. */
private val UiState.preprocessingLabel: String?
    get() = (model as? ModelStatus.Ready)?.info?.preprocessing

/** Live performance readout; the numbers are the point of an on-device ML demo. */
@Composable
private fun Hud(frame: FrameInfo?, preprocessing: String?) {
    // Two rows: five chips do not fit across a phone in portrait.
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HudChip("FPS", frame?.let { "%.1f".format(it.fps) } ?: "–")
            HudChip("detect", frame?.let { "${it.detectMs} ms" } ?: "–")
            HudChip("embed", frame?.let { if (it.embedMs > 0) "${it.embedMs} ms" else "off" } ?: "–")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // preprocessMs is whole ms; the native warp usually takes well under one.
            HudChip("prep", frame?.let {
                when {
                    it.embedMs <= 0 -> "off"
                    it.preprocessMs < 1 -> "<1 ms"
                    else -> "${it.preprocessMs} ms"
                }
            } ?: "–")
            HudChip("", preprocessing ?: "–")
            HudChip("SDK", "v${FaceId.VERSION} · ${frame?.backend ?: "–"}")
        }
    }
}

@Composable
private fun HudChip(label: String, value: String) {
    Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.55f)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
            if (label.isNotEmpty()) {
                Text("$label ", fontSize = 11.sp, color = Palette.TextSecondary)
            }
            Text(value, fontSize = 11.sp, color = Palette.Gold, fontFamily = FontFamily.Monospace)
        }
    }
}
