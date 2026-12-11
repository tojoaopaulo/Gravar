package com.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.media.SavedVideoClip
import com.example.ui.CameraViewModel
import com.example.ui.DashcamHudScreen
import com.example.ui.components.PermissionsOnboardingScreen
import com.example.ui.theme.OkCameraTheme

class MainActivity : ComponentActivity() {

    private val viewModel: CameraViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Mantém a tela sempre ligada enquanto o aplicativo estiver aberto (modo dashcam)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            OkCameraTheme {
                val context = LocalContext.current
                val lifecycleOwner = LocalLifecycleOwner.current
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                val requiredPermissions = remember { requiredAppPermissions() }
                var hasPermissions by remember {
                    mutableStateOf(hasAllPermissions(context, requiredPermissions))
                }
                var permanentlyDenied by remember { mutableStateOf(false) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    val granted = requiredPermissions.all { perm ->
                        results[perm] == true ||
                            ContextCompat.checkSelfPermission(context, perm) ==
                            PackageManager.PERMISSION_GRANTED
                    }
                    hasPermissions = granted
                    viewModel.onPermissionsChanged(granted)
                    if (!granted) {
                        permanentlyDenied = requiredPermissions.any { perm ->
                            ContextCompat.checkSelfPermission(context, perm) !=
                                PackageManager.PERMISSION_GRANTED &&
                                !ActivityCompat.shouldShowRequestPermissionRationale(
                                    this@MainActivity,
                                    perm
                                )
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    hasPermissions = hasAllPermissions(context, requiredPermissions)
                    viewModel.onPermissionsChanged(hasPermissions)
                    if (!hasPermissions) {
                        permissionLauncher.launch(requiredPermissions)
                    }
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> {
                                val granted = hasAllPermissions(context, requiredPermissions)
                                hasPermissions = granted
                                viewModel.onPermissionsChanged(granted)
                                viewModel.onScreenResumed()
                            }
                            Lifecycle.Event.ON_PAUSE -> {
                                viewModel.onScreenPaused()
                            }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                if (hasPermissions) {
                    DashcamHudScreen(
                        viewModel = viewModel,
                        uiState = uiState,
                        onOpenClip = { clip -> openVideoInPlayer(context, clip) },
                        onShareClip = { clip -> shareVideoClip(context, clip) }
                    )
                } else {
                    PermissionsOnboardingScreen(
                        permanentlyDenied = permanentlyDenied,
                        onRequestPermissions = {
                            permissionLauncher.launch(requiredPermissions)
                        },
                        onOpenSettings = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null)
                            )
                            startActivity(intent)
                        }
                    )
                }
            }
        }
    }

    private fun requiredAppPermissions(): Array<String> {
        return buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }.toTypedArray()
    }

    private fun hasAllPermissions(context: Context, permissions: Array<String>): Boolean {
        return permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun openVideoInPlayer(context: Context, clip: SavedVideoClip) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(clip.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, getString(R.string.action_open_video)))
        }
    }

    private fun shareVideoClip(context: Context, clip: SavedVideoClip) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, clip.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(
                Intent.createChooser(intent, getString(R.string.action_share_video))
            )
        }
    }
}
