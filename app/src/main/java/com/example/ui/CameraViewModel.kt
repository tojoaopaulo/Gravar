package com.example.ui

import android.app.Application
import android.util.Size
import androidx.camera.core.Preview
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import com.example.data.VideoResolutionPreset
import com.example.session.DashcamSessionController
import com.example.session.DashcamSessionState
import kotlinx.coroutines.flow.StateFlow

typealias CameraUiState = DashcamSessionState

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val sessionController = DashcamSessionController.getInstance(application)

    val uiState: StateFlow<DashcamSessionState> = sessionController.uiState
    val serviceLifecycleOwner: StateFlow<LifecycleOwner?> = sessionController.serviceLifecycleOwner
    val codecRecoverySignal: StateFlow<Int> = sessionController.codecRecoverySignal

    fun onPermissionsChanged(granted: Boolean) {
        sessionController.onPermissionsChanged(granted)
    }

    fun onScreenResumed() {
        sessionController.onScreenResumed()
    }

    fun onScreenPaused() {
        sessionController.onScreenPaused()
    }

    fun createEncoderSurfaceProvider(preset: VideoResolutionPreset): Preview.SurfaceProvider {
        return sessionController.createEncoderSurfaceProvider(preset)
    }

    fun resolveEncoderSize(preset: VideoResolutionPreset): Size {
        return sessionController.resolveEncoderSize(preset)
    }

    fun updateOrientationHint(degrees: Int) {
        sessionController.updateOrientationHint(degrees)
    }

    fun stopCameraBuffering() {
        sessionController.stopCameraBuffering()
    }

    fun onStartRecordingClicked() {
        sessionController.onStartRecordingClicked()
    }

    fun onStopRecordingClicked() {
        sessionController.onStopRecordingClicked()
    }

    fun toggleVoiceControl() {
        sessionController.toggleVoiceControl()
    }

    fun setBackgroundModeEnabled(enabled: Boolean) {
        sessionController.setBackgroundModeEnabled(enabled)
    }

    fun needsNotificationPermissionForBackground(): Boolean {
        return sessionController.needsNotificationPermissionForBackground()
    }

    fun selectResolution(preset: VideoResolutionPreset) {
        sessionController.selectResolution(preset)
    }

    fun refreshSavedClips() {
        sessionController.refreshSavedClips()
    }

    fun dismissBanner() {
        sessionController.dismissBanner()
    }
}
