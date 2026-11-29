package dev.localml.faceid

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.localml.faceid.ui.App
import dev.localml.faceid.ui.theme.AppTheme

/**
 * Single-activity host. All state lives in [dev.localml.faceid.ui.FaceViewModel], so the activity
 * stays a thin shell and survives configuration changes without re-loading the ML model.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Draw behind system bars so the camera preview is full-bleed; Composables apply insets.
        enableEdgeToEdge()
        setContent {
            AppTheme {
                App()
            }
        }
    }
}
