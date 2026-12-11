package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.session.DashcamSessionController
import com.example.ui.DashcamHudScreen
import com.example.ui.CameraViewModel
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

    private val requestPermissions =
        ActivityResultContracts.RequestMultiplePermissions()

    private val permissionsLauncher =
        registerForActivityResult(requestPermissions) { result ->
            // Considera concedido se CAMERA e RECORD_AUDIO vieram true.
            // Se o usuário já tinha concedido antes, o map pode não conter a chave
            // (não foi solicitada), então checamos a permissão efetiva também.
            val cameraOk = result[Manifest.permission.CAMERA] == true ||
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
            val audioOk = result[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

            val granted = cameraOk && audioOk

            // Notifica o controller (singleton) — é ele quem decide
            // se o VoiceCommandListener deve iniciar/parar.
            DashcamSessionController.getInstance(this)
                .onPermissionsChanged(granted)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRuntimePermissions()

        setContent {
            MyApplicationTheme {
                val viewModel: CameraViewModel = viewModel()
                DashcamHudScreen(viewModel = viewModel)
            }
        }
    }

    private fun requestRuntimePermissions() {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.CAMERA
                ) != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.CAMERA)

            if (ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.RECORD_AUDIO)

            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        } else {
            // Permissões já estavam concedidas de sessões anteriores:
            // avisa o controller imediatamente pra ele iniciar a voz.
            DashcamSessionController.getInstance(this)
                .onPermissionsChanged(true)
        }
    }
}