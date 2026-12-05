package com.example.snaphq

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.snaphq.video.VideoOptimizer
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var videoOptimizer: VideoOptimizer
    private var incomingSharedUri by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        videoOptimizer = VideoOptimizer(applicationContext)
        incomingSharedUri = extractSharedVideoUri(intent)

        setContent {
            SnapHQTheme {
                SnapHQScreen(
                    videoOptimizer = videoOptimizer,
                    incomingSharedUri = incomingSharedUri,
                    onIncomingUriConsumed = { incomingSharedUri = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingSharedUri = extractSharedVideoUri(intent)
    }

    private fun extractSharedVideoUri(intent: Intent?): Uri? {
        if (intent?.action != Intent.ACTION_SEND) return null
        if (intent.type?.startsWith("video/") != true) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }
}

private enum class UiState { IDLE, PROCESSING }

@Composable
private fun SnapHQTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = Color(0xFFFFFC00),
        background = Color(0xFF121212),
        surface = Color(0xFF1E1E1E)
    )
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun SnapHQScreen(
    videoOptimizer: VideoOptimizer,
    incomingSharedUri: Uri?,
    onIncomingUriConsumed: () -> Unit
) {
    var uiState by remember { mutableStateOf(UiState.IDLE) }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    fun runOptimize(uri: Uri) {
        if (uiState == UiState.PROCESSING) return
        uiState = UiState.PROCESSING

        videoOptimizer.optimize(uri, object : VideoOptimizer.Callback {
            override fun onSuccess(savedUri: Uri) {
                uiState = UiState.IDLE
                videoOptimizer.shareToSnapchat(savedUri)
            }

            override fun onError(exception: Exception) {
                uiState = UiState.IDLE
                coroutineScope.launch {
                    snackbarHostState.showSnackbar(
                        "Couldn't process that video: ${exception.message ?: "unknown error"}"
                    )
                }
            }
        })
    }

    val pickVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        uri?.let(::runOptimize)
    }

    LaunchedEffect(incomingSharedUri) {
        incomingSharedUri?.let { uri ->
            runOptimize(uri)
            onIncomingUriConsumed()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            when (uiState) {
                UiState.IDLE -> Button(
                    onClick = {
                        pickVideoLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    }
                ) {
                    Text("Select Video & Send to Snapchat")
                }

                UiState.PROCESSING -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text("Optimizing video\u2026")
                }
            }
        }
    }
}
