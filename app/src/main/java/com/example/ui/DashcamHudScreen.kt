package com.example.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.ScreenLockPortrait
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.VideoResolutionPreset
import com.example.media.RecorderState
import com.example.media.SavedVideoClip
import com.example.ui.components.CameraPreviewSurface
import com.example.ui.components.SavedClipsBottomSheet
import com.example.ui.theme.BufferEmerald
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassScrim
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.RecordCrimson
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.VoiceCyan
import com.example.ui.theme.WarningAmber
import java.util.Locale


@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashcamHudScreen(
    viewModel: CameraViewModel,
    uiState: CameraUiState,
    onOpenClip: (SavedVideoClip) -> Unit,
    onShareClip: (SavedVideoClip) -> Unit,
    modifier: Modifier = Modifier
) {
    var showClipsSheet by remember { mutableStateOf(false) }
    var showResolutionMenu by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.setBackgroundModeEnabled(true)
    }

    val isBackgroundActive = uiState.backgroundModeEnabled || uiState.isBackgroundServiceActive

    val telemetry = uiState.telemetry
    val isRecording = telemetry.state == RecorderState.RECORDING
    val isBuffering = telemetry.state == RecorderState.BUFFERING
    val isSaving = telemetry.state == RecorderState.SAVING

    val pulseTransition = rememberInfiniteTransition(label = "rec_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "rec_pulse_alpha"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        // Câmera traseira em tela cheia
        CameraPreviewSurface(
            viewModel = viewModel,
            resolutionPreset = uiState.resolutionPreset,
            modifier = Modifier.fillMaxSize()
        )

        // Gradientes sutis nas bordas superior e inferior para leitura do HUD
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xAA090C12), Color.Transparent)
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(210.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xCC090C12))
                    )
                )
        )

        // Borda vermelha pulsante ao gravar definitivamente
        if (isRecording) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(
                        width = 3.dp,
                        color = RecordCrimson.copy(alpha = pulseAlpha * 0.75f)
                    )
            )
        }

        // Barra Superior de Telemetria
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .widthIn(max = 680.dp)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusTelemetryPill(
                    state = telemetry.state,
                    bufferedSeconds = telemetry.bufferedSeconds,
                    recordingElapsedMs = telemetry.recordingElapsedMs,
                    pulseAlpha = pulseAlpha
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Botão de modo em 2º plano (tela bloqueada)
                    val bgTint = if (isBackgroundActive) VoiceCyan else TextPrimary
                    Surface(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(50))
                            .clickable {
                                if (isBackgroundActive) {
                                    viewModel.setBackgroundModeEnabled(false)
                                } else if (
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    viewModel.needsNotificationPermissionForBackground()
                                ) {
                                    notificationPermissionLauncher.launch(
                                        Manifest.permission.POST_NOTIFICATIONS
                                    )
                                } else {
                                    viewModel.setBackgroundModeEnabled(true)
                                }
                            }
                            .testTag("background_mode_button"),
                        shape = RoundedCornerShape(50),
                        color = if (isBackgroundActive) {
                            VoiceCyan.copy(alpha = 0.16f)
                        } else {
                            GlassScrim
                        },
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isBackgroundActive) {
                                VoiceCyan.copy(alpha = 0.75f)
                            } else {
                                GlassBorder
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = if (isBackgroundActive) {
                                    Icons.Filled.ScreenLockPortrait
                                } else {
                                    Icons.Filled.LockOpen
                                },
                                contentDescription = stringResource(R.string.action_toggle_background),
                                tint = bgTint,
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = stringResource(
                                    if (isBackgroundActive) {
                                        R.string.bg_mode_on
                                    } else {
                                        R.string.bg_mode_off
                                    }
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = bgTint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    // Indicador de resolução + seletor
                    Box {
                        Surface(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(50))
                                .clickable(enabled = !isRecording && !isSaving) {
                                    showResolutionMenu = true
                                }
                                .testTag("resolution_button"),
                            shape = RoundedCornerShape(50),
                            color = GlassScrim,
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.HighQuality,
                                    contentDescription = stringResource(R.string.action_resolution),
                                    tint = if (isRecording) TextMuted else TextPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "${minOf(telemetry.activeResolution.width, telemetry.activeResolution.height)}p",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isRecording) TextMuted else TextPrimary
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = showResolutionMenu,
                            onDismissRequest = { showResolutionMenu = false },
                            containerColor = ObsidianSurface
                        ) {
                            VideoResolutionPreset.entries.forEach { preset ->
                                val label = when (preset) {
                                    VideoResolutionPreset.AUTO_MAX -> stringResource(R.string.res_auto_max)
                                    VideoResolutionPreset.FHD_1080P -> stringResource(R.string.res_1080p)
                                    VideoResolutionPreset.HD_720P -> stringResource(R.string.res_720p)
                                }
                                val isSelected = preset == uiState.resolutionPreset
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (isSelected) {
                                                BufferEmerald
                                            } else {
                                                TextPrimary
                                            }
                                        )
                                    },
                                    trailingIcon = if (isSelected) {
                                        {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                tint = BufferEmerald,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        showResolutionMenu = false
                                        viewModel.selectResolution(preset)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Banner de confirmação ou erro
            AnimatedVisibility(
                visible = uiState.bannerMessage != null,
                enter = fadeIn() + slideInVertically { -it / 2 },
                exit = fadeOut() + slideOutVertically { -it / 2 }
            ) {
                uiState.bannerMessage?.let { msg ->
                    val accent = if (uiState.bannerIsError) RecordCrimson else BufferEmerald
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.dismissBanner() }
                            .testTag("status_banner"),
                        shape = RoundedCornerShape(16.dp),
                        color = GlassScrim,
                        border = BorderStroke(1.dp, accent.copy(alpha = 0.65f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = if (uiState.bannerIsError) {
                                    Icons.Filled.ErrorOutline
                                } else {
                                    Icons.Filled.CheckCircle
                                },
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Dock Inferior: Cápsula de Voz + Controles Manuais de Backup
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .widthIn(max = 680.dp)
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            VoiceStatusCapsule(
                isRecording = isRecording,
                voiceEnabled = uiState.voiceControlEnabled,
                voiceAvailable = uiState.voiceStatus.isAvailable,
                isListening = uiState.voiceStatus.isListening,
                lastHeardText = uiState.voiceStatus.lastHeardText,
                audioActive = telemetry.audioActive
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Galeria de Clipes Salvos
                Surface(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable {
                            viewModel.refreshSavedClips()
                            showClipsSheet = true
                        }
                        .testTag("clips_button"),
                    shape = CircleShape,
                    color = GlassScrim,
                    border = BorderStroke(1.dp, GlassBorder)
                ) {
                    Box(
                        modifier = Modifier.size(56.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        BadgedBox(
                            badge = {
                                if (uiState.savedClips.isNotEmpty()) {
                                    Badge(
                                        containerColor = BufferEmerald,
                                        contentColor = ObsidianBg
                                    ) {
                                        Text(
                                            text = uiState.savedClips.size.toString(),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VideoLibrary,
                                contentDescription = stringResource(R.string.action_clips),
                                tint = TextPrimary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }

                // Botão Principal Manual ("Gravar" / "Parar")
                ShutterActionButton(
                    state = telemetry.state,
                    pulseAlpha = pulseAlpha,
                    onStartRecord = { viewModel.onStartRecordingClicked() },
                    onStopRecord = { viewModel.onStopRecordingClicked() }
                )

                // Alternar Escuta Contínua de Voz
                val micTint = when {
                    !uiState.voiceStatus.isAvailable -> TextMuted
                    uiState.voiceControlEnabled -> VoiceCyan
                    else -> TextSecondary
                }
                Surface(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable { viewModel.toggleVoiceControl() }
                        .testTag("toggle_voice_button"),
                    shape = CircleShape,
                    color = GlassScrim,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (uiState.voiceControlEnabled) VoiceCyan.copy(alpha = 0.55f) else GlassBorder
                    )
                ) {
                    Box(
                        modifier = Modifier.size(56.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (uiState.voiceControlEnabled) {
                                Icons.Filled.Mic
                            } else {
                                Icons.Filled.MicOff
                            },
                            contentDescription = stringResource(R.string.action_toggle_voice),
                            tint = micTint,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }

    }

    if (showClipsSheet) {
        SavedClipsBottomSheet(
            clips = uiState.savedClips,
            onDismiss = { showClipsSheet = false },
            onOpenClip = { clip ->
                showClipsSheet = false
                onOpenClip(clip)
            },
            onShareClip = onShareClip
        )
    }
}

@Composable
private fun StatusTelemetryPill(
    state: RecorderState,
    bufferedSeconds: Float,
    recordingElapsedMs: Long,
    pulseAlpha: Float
) {
    val borderColor = when (state) {
        RecorderState.RECORDING -> RecordCrimson.copy(alpha = 0.8f)
        RecorderState.BUFFERING -> BufferEmerald.copy(alpha = 0.65f)
        RecorderState.SAVING -> VoiceCyan.copy(alpha = 0.7f)
        RecorderState.ERROR -> RecordCrimson
        RecorderState.INITIALIZING -> GlassBorder
    }

    val progress by animateFloatAsState(
        targetValue = (bufferedSeconds / 30f).coerceIn(0f, 1f),
        animationSpec = tween(250),
        label = "buffer_arc"
    )

    Surface(
        modifier = Modifier.testTag("telemetry_pill"),
        shape = RoundedCornerShape(50),
        color = GlassScrim,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (state) {
                RecorderState.BUFFERING -> {
                    Box(
                        modifier = Modifier.size(22.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawArc(
                                color = BufferEmerald.copy(alpha = 0.2f),
                                startAngle = -90f,
                                sweepAngle = 360f,
                                useCenter = false,
                                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                            )
                            drawArc(
                                color = BufferEmerald,
                                startAngle = -90f,
                                sweepAngle = 360f * progress,
                                useCenter = false,
                                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.status_buffering),
                        style = MaterialTheme.typography.labelLarge,
                        color = BufferEmerald
                    )
                    Text(
                        text = String.format(Locale.US, "%02ds", bufferedSeconds.toInt().coerceAtMost(30)),
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPrimary
                    )
                }

                RecorderState.RECORDING -> {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .alpha(pulseAlpha)
                            .clip(CircleShape)
                            .background(RecordCrimson)
                    )
                    Text(
                        text = stringResource(R.string.status_recording),
                        style = MaterialTheme.typography.labelLarge,
                        color = RecordCrimson,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = formatRecordingTimer(bufferedSeconds, recordingElapsedMs),
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPrimary
                    )
                }

                RecorderState.SAVING -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = VoiceCyan
                    )
                    Text(
                        text = stringResource(R.string.status_saving),
                        style = MaterialTheme.typography.labelLarge,
                        color = VoiceCyan
                    )
                }

                RecorderState.INITIALIZING -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = WarningAmber
                    )
                    Text(
                        text = stringResource(R.string.status_initializing),
                        style = MaterialTheme.typography.labelLarge,
                        color = WarningAmber
                    )
                }

                RecorderState.ERROR -> {
                    Icon(
                        imageVector = Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        tint = RecordCrimson,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.status_error),
                        style = MaterialTheme.typography.labelLarge,
                        color = RecordCrimson
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceStatusCapsule(
    isRecording: Boolean,
    voiceEnabled: Boolean,
    voiceAvailable: Boolean,
    isListening: Boolean,
    lastHeardText: String?,
    audioActive: Boolean
) {
    val label = when {
        !voiceAvailable -> stringResource(R.string.voice_unavailable)
        !voiceEnabled -> stringResource(R.string.voice_paused)
        isRecording -> stringResource(R.string.voice_listening_stop)
        else -> stringResource(R.string.voice_listening_start)
    }

    val accent = when {
        !voiceAvailable -> WarningAmber
        !voiceEnabled -> TextSecondary
        isRecording -> RecordCrimson
        isListening -> VoiceCyan
        else -> TextSecondary
    }

    Surface(
        modifier = Modifier.testTag("voice_status_capsule"),
        shape = RoundedCornerShape(20.dp),
        color = GlassScrim,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = TextPrimary
                )
                if (!audioActive) {
                    Text(
                        text = "• SEM ÁUDIO",
                        style = MaterialTheme.typography.labelSmall,
                        color = WarningAmber
                    )
                }
            }
            if (!lastHeardText.isNullOrBlank() && voiceEnabled && voiceAvailable) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = stringResource(R.string.voice_last_heard, lastHeardText),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ShutterActionButton(
    state: RecorderState,
    pulseAlpha: Float,
    onStartRecord: () -> Unit,
    onStopRecord: () -> Unit
) {
    val isRecording = state == RecorderState.RECORDING
    val isReadyToStart = state == RecorderState.BUFFERING
    val isBusy = state == RecorderState.INITIALIZING || state == RecorderState.SAVING || state == RecorderState.ERROR

    if (isRecording) {
        Surface(
            modifier = Modifier
                .height(68.dp)
                .clip(RoundedCornerShape(34.dp))
                .clickable(onClick = onStopRecord)
                .testTag("stop_button"),
            shape = RoundedCornerShape(34.dp),
            color = RecordCrimson,
            border = BorderStroke(2.dp, TextPrimary.copy(alpha = 0.85f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Stop,
                    contentDescription = stringResource(R.string.action_stop),
                    tint = TextPrimary,
                    modifier = Modifier.size(26.dp)
                )
                Text(
                    text = stringResource(R.string.action_stop).uppercase(),
                    style = MaterialTheme.typography.labelLarge,
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    } else {
        Box(
            modifier = Modifier
                .size(78.dp)
                .clip(CircleShape)
                .border(
                    width = 3.dp,
                    color = if (isReadyToStart) TextPrimary else TextMuted,
                    shape = CircleShape
                )
                .clickable(enabled = isReadyToStart, onClick = onStartRecord)
                .testTag("record_button"),
            contentAlignment = Alignment.Center
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.5.dp,
                    color = BufferEmerald
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(62.dp)
                        .clip(CircleShape)
                        .background(RecordCrimson.copy(alpha = if (isReadyToStart) 1f else 0.4f))
                        .alpha(if (isReadyToStart) 1f else pulseAlpha),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.action_record).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

private fun formatRecordingTimer(preBufferSec: Float, elapsedMs: Long): String {
    val postSec = (elapsedMs / 1000L).coerceAtLeast(0L)
    val totalSec = preBufferSec.toLong().coerceAtLeast(0L) + postSec
    val postMin = postSec / 60L
    val postRem = postSec % 60L
    val totalMin = totalSec / 60L
    val totalRem = totalSec % 60L
    return String.format(
        Locale.US,
        "+%02d:%02d (%02d:%02d)",
        postMin,
        postRem,
        totalMin,
        totalRem
    )
}