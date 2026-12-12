package com.example.session

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Size
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.R
import com.example.data.AppPreferences
import com.example.data.VideoResolutionPreset
import com.example.media.DashcamRecorderEngine
import com.example.media.EngineTelemetry
import com.example.media.MediaStoreVideoSaver
import com.example.media.RecorderState
import com.example.media.SavedVideoClip
import com.example.service.DashcamForegroundService
import com.example.voice.VoiceCommand
import com.example.voice.VoiceCommandListener
import com.example.voice.VoiceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DashcamSessionState(
    val telemetry: EngineTelemetry = EngineTelemetry(),
    val voiceStatus: VoiceStatus = VoiceStatus(),
    val voiceControlEnabled: Boolean = true,
    val backgroundModeEnabled: Boolean = false,
    val isBackgroundServiceActive: Boolean = false,
    val resolutionPreset: VideoResolutionPreset = VideoResolutionPreset.AUTO_MAX,
    val savedClips: List<SavedVideoClip> = emptyList(),
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false
)

class DashcamSessionController private constructor(
    private val appContext: Context
) {
    companion object {
        @Volatile
        private var instance: DashcamSessionController? = null

        fun getInstance(context: Context): DashcamSessionController {
            return instance ?: synchronized(this) {
                instance ?: DashcamSessionController(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences = AppPreferences(appContext)
    val recorderEngine = DashcamRecorderEngine(appContext)

    private val voiceStatusFlow = MutableStateFlow(VoiceStatus())
    private val savedClipsFlow = MutableStateFlow<List<SavedVideoClip>>(emptyList())
    private val bannerFlow = MutableStateFlow<Pair<String, Boolean>?>(null)

    private val _serviceLifecycleOwner = MutableStateFlow<LifecycleOwner?>(null)
    val serviceLifecycleOwner: StateFlow<LifecycleOwner?> = _serviceLifecycleOwner.asStateFlow()

    val codecRecoverySignal: StateFlow<Int> = recorderEngine.recoverySignal

    @Volatile
    private var permissionsGranted = false

    @Volatile
    private var isScreenActive = false

    @Volatile
    private var latestVoiceEnabled = true

    @Volatile
    private var latestBackgroundEnabled = false

    @Volatile
    private var pendingUserResolutionCheck = false

    private var bannerJob: Job? = null

    private val voiceListener = VoiceCommandListener(
        context = appContext,
        onCommandDetected = { command, _ ->
            handleVoiceCommand(command)
        },
        onStatusChanged = { status ->
            voiceStatusFlow.value = status
        }
    )

    val uiState: StateFlow<DashcamSessionState> = combine(
        recorderEngine.telemetry,
        voiceStatusFlow,
        preferences.voiceEnabled,
        preferences.backgroundEnabled,
        _serviceLifecycleOwner,
        preferences.resolutionPreset,
        savedClipsFlow,
        bannerFlow
    ) { values ->
        val telemetry = values[0] as EngineTelemetry
        val voiceStatus = values[1] as VoiceStatus
        val voiceEnabled = values[2] as Boolean
        val backgroundEnabled = values[3] as Boolean
        val serviceOwner = values[4] as LifecycleOwner?
        val resolution = values[5] as VideoResolutionPreset
        @Suppress("UNCHECKED_CAST")
        val clips = values[6] as List<SavedVideoClip>
        @Suppress("UNCHECKED_CAST")
        val banner = values[7] as Pair<String, Boolean>?

        DashcamSessionState(
            telemetry = telemetry,
            voiceStatus = voiceStatus,
            voiceControlEnabled = voiceEnabled,
            backgroundModeEnabled = backgroundEnabled,
            isBackgroundServiceActive = serviceOwner != null,
            resolutionPreset = resolution,
            savedClips = clips,
            bannerMessage = banner?.first,
            bannerIsError = banner?.second ?: false
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = DashcamSessionState()
    )

    init {
        refreshSavedClips()

        // 👇 ADICIONE ESTE BLOCO
        scope.launch {
            recorderEngine.telemetry.collect {
                syncVoiceState()
            }
        }
        // 👆 FIM DO BLOCO
        
        scope.launch {
            preferences.voiceEnabled.collect { enabled ->
                latestVoiceEnabled = enabled
                syncVoiceState()
            }
        }
        scope.launch {
            preferences.backgroundEnabled.collect { enabled ->
                latestBackgroundEnabled = enabled
                if (enabled && isScreenActive && permissionsGranted) {
                    startForegroundServiceInternal()
                } else if (!enabled && _serviceLifecycleOwner.value != null) {
                    stopForegroundServiceInternal()
                }
            }
        }
    }

    fun hasCameraAndAudioPermissions(): Boolean {
        val cam = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val mic = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        return cam && mic
    }

    fun onPermissionsChanged(granted: Boolean) {
        permissionsGranted = granted
        syncVoiceState()
        if (granted) {
            refreshSavedClips()
            if (latestBackgroundEnabled && isScreenActive && _serviceLifecycleOwner.value == null) {
                startForegroundServiceInternal()
            }
        }
    }

    fun onScreenResumed() {
        isScreenActive = true
        permissionsGranted = hasCameraAndAudioPermissions()
        syncVoiceState()
        if (permissionsGranted && latestBackgroundEnabled && _serviceLifecycleOwner.value == null) {
            startForegroundServiceInternal()
        }
    }

    fun onScreenPaused() {
        isScreenActive = false
        syncVoiceState()
    }

    fun attachServiceLifecycle(owner: LifecycleOwner) {
        _serviceLifecycleOwner.value = owner
        permissionsGranted = hasCameraAndAudioPermissions()
        syncVoiceState()
    }

    fun detachServiceLifecycle(owner: LifecycleOwner) {
        if (_serviceLifecycleOwner.value === owner) {
            _serviceLifecycleOwner.value = null
            syncVoiceState()
            if (!isScreenActive) {
                unbindAllCameraAndStopEngine()
            }
        }
    }

    fun setBackgroundModeEnabled(enabled: Boolean) {
        latestBackgroundEnabled = enabled
        scope.launch {
            preferences.setBackgroundEnabled(enabled)
            if (enabled) {
                if (permissionsGranted || hasCameraAndAudioPermissions()) {
                    startForegroundServiceInternal()
                    showBanner(
                        appContext.getString(R.string.bg_mode_enabled_banner),
                        isError = false
                    )
                }
            } else {
                stopForegroundServiceInternal()
                if (isScreenActive) {
                    showBanner(
                        appContext.getString(R.string.bg_mode_disabled_banner),
                        isError = false
                    )
                }
            }
        }
    }

    fun disableBackgroundModeFromService() {
        latestBackgroundEnabled = false
        scope.launch {
            preferences.setBackgroundEnabled(false)
            _serviceLifecycleOwner.value = null
            syncVoiceState()
            if (!isScreenActive) {
                unbindAllCameraAndStopEngine()
            } else {
                showBanner(
                    appContext.getString(R.string.bg_mode_disabled_banner),
                    isError = false
                )
            }
        }
    }

    fun onTaskRemovedFromRecents() {
        latestBackgroundEnabled = false
        scope.launch {
            preferences.setBackgroundEnabled(false)
            isScreenActive = false
            _serviceLifecycleOwner.value = null
            voiceListener.stop()
            unbindAllCameraAndStopEngine()
        }
    }

    private fun startForegroundServiceInternal() {
        if (!hasCameraAndAudioPermissions()) return
        val intent = Intent(appContext, DashcamForegroundService::class.java).apply {
            action = DashcamForegroundService.ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(appContext, intent)
        }
    }

    private fun stopForegroundServiceInternal() {
        runCatching {
            appContext.stopService(Intent(appContext, DashcamForegroundService::class.java))
        }
    }

    private fun unbindAllCameraAndStopEngine() {
        runCatching {
            val future = ProcessCameraProvider.getInstance(appContext)
            future.addListener(
                {
                    runCatching { future.get().unbindAll() }
                    recorderEngine.stopPipelines()
                },
                ContextCompat.getMainExecutor(appContext)
            )
        }.onFailure {
            recorderEngine.stopPipelines()
        }
    }
        
            private var isVoiceActive = false // 👈 TRAVA PARA NÃO FICAR LIGANDO E DESLIGANDO

        private fun syncVoiceState() {
        val serviceRunning = _serviceLifecycleOwner.value != null
        val hasPerms = permissionsGranted || hasCameraAndAudioPermissions()
        
        // 👇 VERIFICA SE ESTÁ GRAVANDO
        val isRecording = recorderEngine.telemetry.value.state == RecorderState.RECORDING
        
        // Só escuta se tiver permissão, voz ligada, NÃO estiver gravando, e tela ativa
        val shouldListen = hasPerms && latestVoiceEnabled && !isRecording && (isScreenActive || serviceRunning)

        if (shouldListen && !isVoiceActive) {
            isVoiceActive = true
            voiceListener.start()
        } else if (!shouldListen && isVoiceActive) {
            isVoiceActive = false
            voiceListener.stop()
        }
    }

    fun createEncoderSurfaceProvider(preset: VideoResolutionPreset): Preview.SurfaceProvider {
        return recorderEngine.createEncoderSurfaceProvider(preset) { activeSize ->
            if (pendingUserResolutionCheck) {
                pendingUserResolutionCheck = false
                val actualHeight = minOf(activeSize.width, activeSize.height)
                if ((preset == VideoResolutionPreset.AUTO_MAX ||
                        preset == VideoResolutionPreset.FHD_1080P) &&
                    actualHeight < 1080
                ) {
                    scope.launch {
                        showBanner(
                            appContext.getString(R.string.res_limit_banner, actualHeight),
                            isError = false
                        )
                    }
                }
            }
        }
    }

    fun resolveEncoderSize(preset: VideoResolutionPreset): Size {
        return recorderEngine.resolveSupportedSize(preset)
    }

    fun updateOrientationHint(degrees: Int) {
        recorderEngine.updateOrientationHint(degrees)
    }

    fun stopCameraBuffering() {
        recorderEngine.stopPipelines()
    }

    fun onStartRecordingClicked() {
        if (recorderEngine.telemetry.value.state == RecorderState.BUFFERING) {
            recorderEngine.startRecording()
        }
    }

        fun onStopRecordingClicked() {
        if (recorderEngine.telemetry.value.state == RecorderState.RECORDING) {
            recorderEngine.stopAndSaveRecording { result ->
                result.onSuccess { clip ->
                    showBanner(
                        appContext.getString(R.string.save_success_banner, clip.displayName),
                        isError = false
                    )
                    refreshSavedClips()
                }.onFailure { err ->
                    showBanner(
                        appContext.getString(
                            R.string.save_error_banner,
                            err.localizedMessage ?: "erro desconhecido"
                        ),
                        isError = true
                    )
                }
                
                // 👇 AQUI: Salva o vídeo, pausa o áudio e DEVOLVE O MICROFONE PARA O GOOGLE
                recorderEngine.pauseAudioForVoice()
                syncVoiceState()
            }
        }
    }

        private fun handleVoiceCommand(command: VoiceCommand) {
        when (command) {
            VoiceCommand.START_RECORDING -> onStartRecordingClicked()
            VoiceCommand.STOP_RECORDING -> onStopRecordingClicked()
        }
    }

    fun toggleVoiceControl() {
        val next = !latestVoiceEnabled
        scope.launch {
            preferences.setVoiceEnabled(next)
        }
    }

    fun selectResolution(preset: VideoResolutionPreset) {
        val telemetry = recorderEngine.telemetry.value
        if (telemetry.state == RecorderState.RECORDING || telemetry.state == RecorderState.SAVING) {
            return
        }
        if (uiState.value.resolutionPreset == preset) {
            val actualHeight = minOf(telemetry.activeResolution.width, telemetry.activeResolution.height)
            if ((preset == VideoResolutionPreset.AUTO_MAX ||
                    preset == VideoResolutionPreset.FHD_1080P) &&
                actualHeight < 1080 &&
                telemetry.state == RecorderState.BUFFERING
            ) {
                showBanner(
                    appContext.getString(R.string.res_limit_banner, actualHeight),
                    isError = false
                )
            }
            return
        }
        pendingUserResolutionCheck = true
        scope.launch {
            preferences.setResolutionPreset(preset)
        }
    }

    fun refreshSavedClips() {
        scope.launch {
            savedClipsFlow.value = MediaStoreVideoSaver.loadAppSavedClips(appContext)
        }
    }

    fun dismissBanner() {
        bannerFlow.value = null
    }

    private fun showBanner(message: String, isError: Boolean) {
        bannerFlow.value = message to isError
        bannerJob?.cancel()
        bannerJob = scope.launch {
            delay(4_500L)
            if (bannerFlow.value?.first == message) {
                bannerFlow.value = null
            }
        }
    }

    fun needsNotificationPermissionForBackground(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
    }
}
