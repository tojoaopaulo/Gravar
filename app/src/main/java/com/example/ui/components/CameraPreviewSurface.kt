package com.example.ui.components

import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.VideoResolutionPreset
import com.example.ui.CameraViewModel
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@Composable
fun CameraPreviewSurface(
    viewModel: CameraViewModel,
    resolutionPreset: VideoResolutionPreset,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activityLifecycleOwner = LocalLifecycleOwner.current
    val serviceLifecycleOwner by viewModel.serviceLifecycleOwner.collectAsStateWithLifecycle()
    val codecRecoverySignal by viewModel.codecRecoverySignal.collectAsStateWithLifecycle()

    val effectiveLifecycleOwner = serviceLifecycleOwner ?: activityLifecycleOwner

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    var boundCameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var activeDisplayPreview by remember { mutableStateOf<Preview?>(null) }
    var rebindCounter by remember { mutableIntStateOf(0) }
    var wasStoppedWithoutService by remember { mutableStateOf(false) }

    DisposableEffect(activityLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            val bgActive = viewModel.serviceLifecycleOwner.value != null
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (!bgActive && wasStoppedWithoutService) {
                        wasStoppedWithoutService = false
                        rebindCounter++
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    activeDisplayPreview?.surfaceProvider = previewView.surfaceProvider
                }
                Lifecycle.Event.ON_PAUSE -> {
                    if (bgActive) {
                        activeDisplayPreview?.surfaceProvider = null
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    if (!bgActive) {
                        wasStoppedWithoutService = true
                        boundCameraProvider?.unbindAll()
                        viewModel.stopCameraBuffering()
                    }
                }
                else -> Unit
            }
        }
        activityLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            activityLifecycleOwner.lifecycle.removeObserver(observer)
            if (viewModel.serviceLifecycleOwner.value == null) {
                boundCameraProvider?.unbindAll()
                viewModel.stopCameraBuffering()
            } else {
                activeDisplayPreview?.surfaceProvider = null
            }
        }
    }

    LaunchedEffect(effectiveLifecycleOwner, resolutionPreset, rebindCounter, codecRecoverySignal) {
        val provider = suspendCoroutine<ProcessCameraProvider> { cont ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                { cont.resume(future.get()) },
                ContextCompat.getMainExecutor(context)
            )
        }
        boundCameraProvider = provider

        provider.unbindAll()
        viewModel.stopCameraBuffering()

        val cameraSelector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }

        val targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
        val targetSize = viewModel.resolveEncoderSize(resolutionPreset)

        fun buildSelector(
            preferredSize: Size,
            strictExact: Boolean,
            prefer16x9: Boolean = true
        ): ResolutionSelector {
            val aspectStrategy = if (prefer16x9) {
                AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            } else {
                AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            }
            return ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspectStrategy)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        preferredSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .setResolutionFilter { supportedSizes, _ ->
                    val exact = supportedSizes.filter {
                        (it.width == preferredSize.width && it.height == preferredSize.height) ||
                            (it.width == preferredSize.height && it.height == preferredSize.width)
                    }
                    when {
                        strictExact -> exact
                        exact.isNotEmpty() -> exact + supportedSizes.filterNot { it in exact }
                        else -> supportedSizes
                    }
                }
                .build()
        }

        fun createDisplayPreview(displayTarget: Size, prefer16x9: Boolean): Preview {
            return Preview.Builder()
                .setTargetRotation(targetRotation)
                .setResolutionSelector(
                    buildSelector(
                        preferredSize = displayTarget,
                        strictExact = false,
                        prefer16x9 = prefer16x9
                    )
                )
                .build()
                .also {
                    if (activityLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                }
        }

        fun createEncoderPreview(encoderTarget: Size, strictExact: Boolean): Preview {
            return Preview.Builder()
                .setTargetRotation(targetRotation)
                .setResolutionSelector(
                    buildSelector(
                        preferredSize = encoderTarget,
                        strictExact = strictExact,
                        prefer16x9 = true
                    )
                )
                .build()
                .also {
                    it.surfaceProvider = viewModel.createEncoderSurfaceProvider(resolutionPreset)
                }
        }

        data class BindingPlan(
            val encoderTarget: Size,
            val strictEncoder: Boolean,
            val displayTarget: Size,
            val display16x9: Boolean
        )

        val wantsFhd = resolutionPreset == VideoResolutionPreset.AUTO_MAX ||
            resolutionPreset == VideoResolutionPreset.FHD_1080P

        val bindingPlans = buildList {
            if (wantsFhd && (targetSize.width >= 1920 || targetSize.height >= 1920)) {
                // Planos estritos de 1080p: impedem que CameraX caia para 720p antes de tentar display reduzido
                add(BindingPlan(targetSize, true, Size(1280, 720), true))
                add(BindingPlan(targetSize, true, Size(854, 480), true))
                add(BindingPlan(targetSize, true, Size(640, 480), false))
            }
            add(BindingPlan(targetSize, false, Size(1280, 720), true))
            if (targetSize.width >= 1920 || targetSize.height >= 1920) {
                add(BindingPlan(Size(1280, 720), false, Size(1280, 720), true))
            }
            add(BindingPlan(Size(640, 480), false, Size(640, 480), false))
        }.distinct()

        var boundCamera: androidx.camera.core.Camera? = null
        var boundDisplayPreview: Preview? = null

        for (plan in bindingPlans) {
            val encPreview = createEncoderPreview(plan.encoderTarget, plan.strictEncoder)
            val dispPreview = createDisplayPreview(plan.displayTarget, plan.display16x9)
            try {
                provider.unbindAll()
                viewModel.stopCameraBuffering()
                // encoderPreview primeiro para ter prioridade na seleção de resolução 1080p
                boundCamera = provider.bindToLifecycle(
                    effectiveLifecycleOwner,
                    cameraSelector,
                    encPreview,
                    dispPreview
                )
                boundDisplayPreview = dispPreview
                break
            } catch (t: Throwable) {
                Log.w(
                    "CameraPreviewSurface",
                    "Falha ao vincular encoder=${plan.encoderTarget.width}x${plan.encoderTarget.height} (estrito=${plan.strictEncoder}) + display=${plan.displayTarget.width}x${plan.displayTarget.height}",
                    t
                )
            }
        }

        if (boundCamera == null) {
            runCatching {
                provider.unbindAll()
                viewModel.stopCameraBuffering()
                val fallbackDisplay = createDisplayPreview(Size(1280, 720), true)
                boundCamera = provider.bindToLifecycle(
                    effectiveLifecycleOwner,
                    cameraSelector,
                    fallbackDisplay
                )
                boundDisplayPreview = fallbackDisplay
            }
        }

        activeDisplayPreview = boundDisplayPreview
        boundCamera?.let { camera ->
            viewModel.updateOrientationHint(
                camera.cameraInfo.getSensorRotationDegrees(targetRotation)
            )
            previewView.setOnTouchListener { view, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                    val action = FocusMeteringAction.Builder(point)
                        .setAutoCancelDuration(3, TimeUnit.SECONDS)
                        .build()
                    camera.cameraControl.startFocusAndMetering(action)
                    view.performClick()
                }
                true
            }
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}
