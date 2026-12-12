package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.session.DashcamSessionController
import com.example.ui.CameraViewModel
import com.example.ui.DashcamHudScreen

class MainActivity : ComponentActivity() {

    private val requestPermissions = ActivityResultContracts.RequestMultiplePermissions()

    private val permissionsLauncher =
        registerForActivityResult(requestPermissions) { result ->
            val cameraOk = result[Manifest.permission.CAMERA] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val audioOk = result[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            
            DashcamSessionController.getInstance(this).onPermissionsChanged(cameraOk && audioOk)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()

        setContent {
            MaterialTheme {
                val viewModel: CameraViewModel = viewModel()
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                DashcamHudScreen(
                    viewModel = viewModel,
                    uiState = uiState,
                    onOpenClip = { /* ação de abrir clipe */ },
                    onShareClip = { /* ação de compartilhar clipe */ }
                )
            }
        }
    }

    // 👇 AQUI ESTÁ A MÁGICA: Avisa o app que a tela acordou!
    override fun onResume() {
        super.onResume()
        DashcamSessionController.getInstance(this).onScreenResumed()
    }

    // 👇 Avisa o app que a tela foi para segundo plano
    override fun onPause() {
        super.onPause()
        DashcamSessionController.getInstance(this).onScreenPaused()
    }

    private fun requestRuntimePermissions() {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.CAMERA)
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        } else {
            // Se já tem permissão, avisa o controlador
            DashcamSessionController.getInstance(this).onPermissionsChanged(true)
        }
    }
}