package com.example.media

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.Preview
import androidx.core.content.ContextCompat
import com.example.data.VideoResolutionPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

enum class RecorderState {
    INITIALIZING,
    BUFFERING,
    RECORDING,
    SAVING,
    ERROR
}

data class EngineTelemetry(
    val state: RecorderState = RecorderState.INITIALIZING,
    val bufferedSeconds: Float = 0f,
    val recordingElapsedMs: Long = 0L,
    val activeResolution: Size = Size(1280, 720),
    val audioActive: Boolean = true,
    val errorMessage: String? = null
)

/**
 * Motor contínuo de pré-gravação retroativa de 30 segundos em RAM (`CircularMediaBuffer`).
 *
 * - Vídeo H.264 contínuo via `Preview` -> `MediaCodec.createInputSurface()`.
 * - Áudio AAC 44.1kHz com timestamps estritamente alinhados por contagem de amostras.
 * - `Mp4MuxerSession` dedicada com garantia de monotonicidade e fallback automático para
 *   somente-vídeo caso a trilha de áudio do dispositivo/emulador rejeite pacotes, assegurando
 *   que as gravações sejam sempre salvas na Galeria.
 */
class DashcamRecorderEngine(
    private val context: Context
) {
    companion object {
        private const val TAG = "OkCamEngine"
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_SAMPLES_PER_FRAME = 1024
        private const val AUDIO_FRAME_DURATION_US = 23_220L
        private const val AUDIO_BIT_RATE = 192_000
        private const val BUFFER_TARGET_SEC = 30f
        private const val CODEC_DEQUEUE_TIMEOUT_US = 20_000L
        private const val MAX_LIVE_BUFFER_BYTES = 100L * 1024L * 1024L
    }

    private val _telemetry = MutableStateFlow(EngineTelemetry())
    val telemetry: StateFlow<EngineTelemetry> = _telemetry.asStateFlow()

    private val _recoverySignal = MutableStateFlow(0)
    val recoverySignal: StateFlow<Int> = _recoverySignal.asStateFlow()

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val surfaceExecutor = Executors.newSingleThreadExecutor()
    private val circularBuffer = CircularMediaBuffer(targetWindowUs = 30_000_000L)

    private val pipelineLock = Any()
    private val pipelineRunning = AtomicBoolean(false)
    private val deprioritizedCodecs = ConcurrentHashMap.newKeySet<String>()
    private val consecutiveReclaimCount = AtomicInteger(0)

    private var videoCodec: MediaCodec? = null
    @Volatile
    private var activeVideoCodecName: String? = null
    private var encoderInputSurface: Surface? = null
    private var videoDrainThread: Thread? = null

    @Volatile
    private var surfaceDoneLatch: CountDownLatch? = null

    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var audioCaptureThread: Thread? = null
    private var audioDrainThread: Thread? = null

    @Volatile
    private var encodedVideoFormat: MediaFormat? = null

    @Volatile
    private var encodedAudioFormat: MediaFormat? = null

    @Volatile
    private var hasCapturedRealAudio: Boolean = false

    @Volatile
    private var engineStartNano: Long = 0L

    @Volatile
    private var orientationHintDegrees: Int = 0

    @Volatile
    private var currentState: RecorderState = RecorderState.INITIALIZING

    @Volatile
    private var recordingStartWallMs: Long = 0L

    private val recordingLock = Any()
    private var liveChannel: Channel<EncodedPacket>? = null
    private var collectorJob: Job? = null
    private var activeSnapshot: BufferSnapshot? = null
    private val collectedLivePackets = ArrayList<EncodedPacket>()
    private var collectedLiveBytes = 0L
    private var tickerJob: Job? = null

    fun resolveSupportedSize(preset: VideoResolutionPreset): Size {
        val candidates = when (preset) {
            VideoResolutionPreset.AUTO_MAX -> listOf(
                Size(1920, 1080),
                Size(1280, 720),
                Size(854, 480),
                Size(640, 480)
            )
            VideoResolutionPreset.FHD_1080P -> listOf(
                Size(1920, 1080),
                Size(1280, 720),
                Size(640, 480)
            )
            VideoResolutionPreset.HD_720P -> listOf(
                Size(1280, 720),
                Size(854, 480),
                Size(640, 480)
            )
        }
        val encoders = findAvcEncoders()
        if (encoders.isNotEmpty()) {
            for (size in candidates) {
                if (encoders.any { isSizeSupportedByCodec(it, size) }) {
                    return size
                }
            }
        }
        return Size(1280, 720)
    }

    fun updateOrientationHint(degrees: Int) {
        orientationHintDegrees = ((degrees % 360) + 360) % 360
    }

    fun createEncoderSurfaceProvider(
        preset: VideoResolutionPreset,
        onPipelineStarted: ((Size) -> Unit)? = null
    ): Preview.SurfaceProvider {
        val targetSize = resolveSupportedSize(preset)
        return Preview.SurfaceProvider { request ->
            val reqSize = request.resolution
            val encodeSize = if (reqSize.width > 0 && reqSize.height > 0) {
                alignSizeToCodec(reqSize)
            } else {
                targetSize
            }

            val surface = startPipelinesForSize(encodeSize, preset.targetBitrate)
            if (surface == null) {
                request.willNotProvideSurface()
                return@SurfaceProvider
            }

            onPipelineStarted?.invoke(_telemetry.value.activeResolution)

            val latch = CountDownLatch(1)
            surfaceDoneLatch = latch
            request.provideSurface(surface, surfaceExecutor) { result ->
                Log.d(TAG, "Surface CameraX finalizada com código=${result.resultCode}")
                latch.countDown()
            }
        }
    }

    private fun isSoftwareEncoder(info: MediaCodecInfo): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            info.isSoftwareOnly
        } else {
            val name = info.name.lowercase()
            name.startsWith("omx.google.") || name.startsWith("c2.android.")
        }
    }

    private fun findAvcEncoders(): List<MediaCodecInfo> {
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos
                .filter { info ->
                    info.isEncoder &&
                        info.supportedTypes.any { it.equals(VIDEO_MIME, ignoreCase = true) }
                }
                .sortedBy { info ->
                    val nameLower = info.name.lowercase()
                    when {
                        deprioritizedCodecs.contains(info.name) -> 3
                        nameLower.contains("goldfish") -> 2
                        isSoftwareEncoder(info) -> 1
                        else -> 0
                    }
                }
        }.getOrDefault(emptyList())
    }

    private fun isSizeSupportedByCodec(info: MediaCodecInfo, size: Size): Boolean {
        val caps = runCatching {
            info.getCapabilitiesForType(VIDEO_MIME)?.videoCapabilities
        }.getOrNull() ?: return false
        return caps.isSizeSupported(size.width, size.height)
    }

    private fun alignSizeToCodec(size: Size): Size {
        val encoders = findAvcEncoders()
        // Nunca truncar 1080 para 1072 se o codificador já aceita 1920x1080 diretamente
        if (encoders.isEmpty() || encoders.any { isSizeSupportedByCodec(it, size) }) {
            return size
        }

        for (info in encoders) {
            val caps = runCatching {
                info.getCapabilitiesForType(VIDEO_MIME)?.videoCapabilities
            }.getOrNull() ?: continue
            val alignW = caps.widthAlignment.coerceAtLeast(2)
            val alignH = caps.heightAlignment.coerceAtLeast(2)
            val w = ((size.width / alignW) * alignW).coerceAtLeast(320)
            val h = ((size.height / alignH) * alignH).coerceAtLeast(240)
            val aligned = Size(w, h)
            if (caps.isSizeSupported(aligned.width, aligned.height)) {
                return aligned
            }
        }

        val fallback = Size(1280, 720)
        return if (encoders.any { isSizeSupportedByCodec(it, fallback) }) fallback else Size(640, 480)
    }

    private fun startPipelinesForSize(requestedSize: Size, preferredBitrate: Int): Surface? {
        stopPipelines()

        synchronized(pipelineLock) {
            circularBuffer.clear()
            encodedVideoFormat = null
            encodedAudioFormat = null
            hasCapturedRealAudio = false
            engineStartNano = System.nanoTime()
            currentState = RecorderState.INITIALIZING
            _telemetry.update {
                it.copy(
                    state = RecorderState.INITIALIZING,
                    bufferedSeconds = 0f,
                    recordingElapsedMs = 0L,
                    activeResolution = requestedSize,
                    errorMessage = null
                )
            }

            val sizeCandidates = buildList {
                add(requestedSize)
                if (requestedSize.width != 1280 || requestedSize.height != 720) {
                    add(Size(1280, 720))
                }
                if (requestedSize.width != 640 || requestedSize.height != 480) {
                    add(Size(640, 480))
                }
            }

            var configuredCodec: MediaCodec? = null
            var configuredCodecName: String? = null
            var configuredSurface: Surface? = null
            var activeSize = requestedSize
            var lastError: Throwable? = null

            for (candidateSize in sizeCandidates) {
                val baseBitrate = when {
                    candidateSize.width >= 1920 || candidateSize.height >= 1920 ->
                        preferredBitrate.coerceIn(5_000_000, 10_000_000)
                    candidateSize.width >= 1280 || candidateSize.height >= 1280 ->
                        preferredBitrate.coerceIn(3_000_000, 5_000_000)
                    else -> 2_000_000
                }

                val codecAttempts = buildList<Pair<String?, MediaCodecInfo.VideoCapabilities?>> {
                    findAvcEncoders().forEach { info ->
                        val caps = runCatching {
                            info.getCapabilitiesForType(VIDEO_MIME)?.videoCapabilities
                        }.getOrNull()
                        if (caps == null || caps.isSizeSupported(candidateSize.width, candidateSize.height)) {
                            add(info.name to caps)
                        }
                    }
                    add(null to null)
                }

                for ((codecName, caps) in codecAttempts) {
                    val safeBitrate = caps?.bitrateRange?.clamp(baseBitrate) ?: baseBitrate
                    val safeFps = caps?.supportedFrameRates?.clamp(30) ?: 30
                    var candidateCodec: MediaCodec? = null
                    var candidateSurface: Surface? = null
                    try {
                        val format = MediaFormat.createVideoFormat(
                            VIDEO_MIME,
                            candidateSize.width,
                            candidateSize.height
                        ).apply {
                            setInteger(
                                MediaFormat.KEY_COLOR_FORMAT,
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                            )
                            setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate)
                            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                                setInteger(MediaFormat.KEY_PRIORITY, 0)
                            }
                        }
                        candidateCodec = if (codecName != null) {
                            MediaCodec.createByCodecName(codecName)
                        } else {
                            MediaCodec.createEncoderByType(VIDEO_MIME)
                        }
                        candidateCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        candidateSurface = candidateCodec.createInputSurface()
                        candidateCodec.start()

                        configuredCodec = candidateCodec
                        configuredCodecName = codecName ?: runCatching { candidateCodec.name }.getOrNull()
                        configuredSurface = candidateSurface
                        activeSize = candidateSize
                        break
                    } catch (t: Throwable) {
                        lastError = t
                        Log.w(
                            TAG,
                            "Falha ao iniciar codificador ($codecName) em ${candidateSize.width}x${candidateSize.height}",
                            t
                        )
                        runCatching { candidateSurface?.release() }
                        runCatching { candidateCodec?.reset() }
                        runCatching { candidateCodec?.release() }
                    }
                }
                if (configuredCodec != null && configuredSurface != null) break
            }

            val vCodec = configuredCodec
            val surface = configuredSurface
            if (vCodec == null || surface == null) {
                Log.e(TAG, "Nenhum codificador H.264 conseguiu iniciar para ${requestedSize.width}x${requestedSize.height}", lastError)
                currentState = RecorderState.ERROR
                _telemetry.update {
                    it.copy(
                        state = RecorderState.ERROR,
                        errorMessage = lastError?.localizedMessage ?: "Erro no codificador de vídeo"
                    )
                }
                return null
            }

            videoCodec = vCodec
            activeVideoCodecName = configuredCodecName
            encoderInputSurface = surface
            pipelineRunning.set(true)

            videoDrainThread = Thread({ drainVideoEncoderLoop(vCodec) }, "OkCamVideoDrain").apply {
                start()
            }

            currentState = RecorderState.BUFFERING
            _telemetry.update {
                it.copy(
                    state = RecorderState.BUFFERING,
                    activeResolution = activeSize,
                    errorMessage = null
                )
            }
            startTelemetryTicker()
            return surface
        }
    }

       @SuppressLint("MissingPermission")
    private fun startAudioPipelineLocked() {
        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPerm) {
            _telemetry.update { it.copy(audioActive = false) }
            return
        }

        val aCodec = try {
            val format = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
            }
            MediaCodec.createEncoderByType(AUDIO_MIME).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Codificador AAC indisponível; operando apenas em vídeo", t)
            _telemetry.update { it.copy(audioActive = false) }
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, // Mantive a sua alteração aqui
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 4
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()

        if (recorder == null) {
            Log.w(TAG, "AudioRecord não inicializado; usando modo somente vídeo")
            runCatching { aCodec.stop() }
            runCatching { aCodec.release() }
            _telemetry.update { it.copy(audioActive = false) }
            return
        }

        val recStarted = runCatching {
            recorder.startRecording()
            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)

        if (!recStarted) {
            Log.w(TAG, "AudioRecord não conseguiu iniciar gravação; usando modo somente vídeo")
            runCatching { recorder.release() }
            runCatching { aCodec.stop() }
            runCatching { aCodec.release() }
            _telemetry.update { it.copy(audioActive = false) }
            return
        }

        audioCodec = aCodec
        audioRecord = recorder
        _telemetry.update { it.copy(audioActive = true) }

        audioCaptureThread = Thread({ captureAudioLoop(recorder, aCodec) }, "OkCamAudioIn").apply {
            start()
        }
        audioDrainThread = Thread({ drainAudioEncoderLoop(aCodec) }, "OkCamAudioDrain").apply {
            start()
        }
    }

    private fun monotonicPtsUs(): Long {
        return ((System.nanoTime() - engineStartNano) / 1_000L).coerceAtLeast(0L)
    }

    private fun drainVideoEncoderLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L

        while (pipelineRunning.get()) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, CODEC_DEQUEUE_TIMEOUT_US)
            } catch (t: Throwable) {
                if (pipelineRunning.get()) {
                    Log.w(TAG, "Codificador de vídeo interrompido inesperadamente; recuperando pipeline", t)
                    activeVideoCodecName?.let { deprioritizedCodecs.add(it) }
                    if (consecutiveReclaimCount.incrementAndGet() <= 3) {
                        engineScope.launch {
                            delay(250L)
                            _recoverySignal.update { it + 1 }
                        }
                    }
                }
                break
            }

            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey("csd-0") || encodedVideoFormat == null) {
                        encodedVideoFormat = outFmt
                    }
                }
                outIdx >= 0 -> {
                    consecutiveReclaimCount.set(0)
                    try {
                        val isPureConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0
                        if (!isPureConfig && info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)

                                var pts = monotonicPtsUs()
                                if (lastPtsUs >= 0L && pts <= lastPtsUs) {
                                    pts = lastPtsUs + 1_000L
                                }
                                lastPtsUs = pts

                                val packet = EncodedPacket(
                                    trackType = MediaTrackType.VIDEO,
                                    data = bytes,
                                    ptsUs = pts,
                                    flags = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
                                )
                                circularBuffer.append(packet)
                                liveChannel?.trySend(packet)
                            }
                        }
                    } finally {
                        runCatching { codec.releaseOutputBuffer(outIdx, false) }
                    }
                }
            }
        }
    }

    private fun captureAudioLoop(recorder: AudioRecord, codec: MediaCodec) {
        val frameBytes = AUDIO_SAMPLES_PER_FRAME * 2
        val pcmChunk = ByteArray(frameBytes)
        val accumulator = ByteArray(frameBytes)
        var accFilled = 0
        var emptyReads = 0

        var audioOriginPtsUs = monotonicPtsUs()
        var totalSamplesRead = 0L
        var firstFrame = true

        while (pipelineRunning.get()) {
            val need = frameBytes - accFilled
            val readBytes = try {
                // 👇 MUDANÇA 1: READ_BLOCKING não perde amostras
                recorder.read(pcmChunk, 0, need, AudioRecord.READ_BLOCKING) 
            } catch (_: Throwable) {
                -1
            }

            if (!pipelineRunning.get()) break

            if (readBytes > 0) {
                if (firstFrame) {
                    firstFrame = false
                    audioOriginPtsUs = monotonicPtsUs()
                    hasCapturedRealAudio = true
                }
                emptyReads = 0
                if (!_telemetry.value.audioActive) {
                    _telemetry.update { it.copy(audioActive = true) }
                }
                System.arraycopy(pcmChunk, 0, accumulator, accFilled, readBytes)
                accFilled += readBytes
                if (accFilled < frameBytes) {
                    continue
                }
                accFilled = 0
            } else {
                emptyReads++
                if (emptyReads >= 12 && _telemetry.value.audioActive) {
                    _telemetry.update { it.copy(audioActive = false) }
                }
                try {
                    Thread.sleep(23L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!hasCapturedRealAudio) {
                    accFilled = 0
                    continue
                }
                java.util.Arrays.fill(accumulator, accFilled, frameBytes, 0.toByte())
                accFilled = 0
            }

            if (!pipelineRunning.get()) break

            val inIdx = try {
                codec.dequeueInputBuffer(10_000L)
            } catch (_: Throwable) {
                break
            }

            if (inIdx >= 0) {
                try {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val copyLen = frameBytes.coerceAtMost(inBuf.remaining())
                        inBuf.put(accumulator, 0, copyLen)
                        
                        // 👇 MUDANÇA 2: Timestamp matemático perfeito (sem saltos)
                        val samplePtsUs = audioOriginPtsUs + (totalSamplesRead * 1_000_000L) / AUDIO_SAMPLE_RATE
                        totalSamplesRead += (copyLen / 2).toLong()
                        
                        codec.queueInputBuffer(inIdx, 0, copyLen, samplePtsUs, 0)
                    }
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private fun drainAudioEncoderLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L

        while (pipelineRunning.get()) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, CODEC_DEQUEUE_TIMEOUT_US)
            } catch (_: Throwable) {
                break
            }

            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey("csd-0") || encodedAudioFormat == null) {
                        encodedAudioFormat = outFmt
                    }
                }
                outIdx >= 0 -> {
                    try {
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && info.size > 0 && hasCapturedRealAudio) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)

                                var pts = if (info.presentationTimeUs > 0L) {
                                    info.presentationTimeUs
                                } else {
                                    monotonicPtsUs()
                                }
                                if (lastPtsUs >= 0L && pts <= lastPtsUs) {
                                    pts = lastPtsUs + AUDIO_FRAME_DURATION_US
                                }
                                lastPtsUs = pts

                                val packet = EncodedPacket(
                                    trackType = MediaTrackType.AUDIO,
                                    data = bytes,
                                    ptsUs = pts,
                                    flags = 0
                                )
                                circularBuffer.append(packet)
                                liveChannel?.trySend(packet)
                            }
                        }
                    } finally {
                        runCatching { codec.releaseOutputBuffer(outIdx, false) }
                    }
                }
            }
        }
    }

    fun startRecording(): Boolean {
        synchronized(recordingLock) {
            if (!pipelineRunning.get() || currentState != RecorderState.BUFFERING) {
                return false
            }

startAudioPipelineLocked()

            val snapshot = circularBuffer.snapshot()
            val channel = Channel<EncodedPacket>(Channel.UNLIMITED)
            activeSnapshot = snapshot
            collectedLivePackets.clear()
            collectedLiveBytes = 0L
            liveChannel = channel
            currentState = RecorderState.RECORDING
            recordingStartWallMs = System.currentTimeMillis()

            _telemetry.update {
                it.copy(
                    state = RecorderState.RECORDING,
                    recordingElapsedMs = 0L,
                    errorMessage = null
                )
            }

            collectorJob = engineScope.launch(Dispatchers.IO) {
                for (pkt in channel) {
                    synchronized(recordingLock) {
                        if (collectedLiveBytes < MAX_LIVE_BUFFER_BYTES) {
                            collectedLivePackets.add(pkt)
                            collectedLiveBytes += pkt.data.size
                        }
                    }
                }
            }
            return true
        }
    }

    fun stopAndSaveRecording(onCompleted: (Result<SavedVideoClip>) -> Unit): Boolean {
        val jobToAwait: Job?
        val snapshot: BufferSnapshot?
        synchronized(recordingLock) {


            if (currentState != RecorderState.RECORDING) return false
            currentState = RecorderState.SAVING


            // 👇 DESLIGA O ÁUDIO DO VÍDEO AQUI PARA DEVOLVER O MICROFONE
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            runCatching { audioCodec?.stop() }
            runCatching { audioCodec?.release() }
            audioCodec = null

            _telemetry.update { it.copy(state = RecorderState.SAVING) }

            liveChannel?.close()
            liveChannel = null
            jobToAwait = collectorJob
            collectorJob = null
            snapshot = activeSnapshot
            activeSnapshot = null
        }

        engineScope.launch(Dispatchers.IO) {
            jobToAwait?.join()

            val combinedPackets: List<EncodedPacket> = synchronized(recordingLock) {
                val snapPackets = snapshot?.packets.orEmpty()
                val merged = ArrayList<EncodedPacket>(snapPackets.size + collectedLivePackets.size)
                merged.addAll(snapPackets)
                merged.addAll(collectedLivePackets)
                collectedLivePackets.clear()
                collectedLiveBytes = 0L
                merged
            }

            val vFmt = encodedVideoFormat
            val aFmt = encodedAudioFormat
            val canUseAudio = hasCapturedRealAudio && aFmt != null && aFmt.containsKey("csd-0")
            val tempFile = File(context.cacheDir, "okcam_rec_${System.currentTimeMillis()}.mp4")

            val result: Result<SavedVideoClip> = if (vFmt == null || !vFmt.containsKey("csd-0") || combinedPackets.isEmpty()) {
                Result.failure(IllegalStateException("Nenhum quadro disponível para gravação"))
            } else {
                var muxResult = Mp4MuxerSession.write(
                    packets = combinedPackets,
                    outputFile = tempFile,
                    videoFormat = vFmt,
                    audioFormat = aFmt,
                    orientationDegrees = orientationHintDegrees,
                    includeAudio = canUseAudio
                )

                // Se a trilha de áudio causar falha no MediaMuxer do aparelho, salva imediatamente só em vídeo
                if (muxResult.isFailure && canUseAudio) {
                    Log.w(TAG, "Muxing com áudio falhou; salvando clipe somente em vídeo", muxResult.exceptionOrNull())
                    tempFile.delete()
                    muxResult = Mp4MuxerSession.write(
                        packets = combinedPackets,
                        outputFile = tempFile,
                        videoFormat = vFmt,
                        audioFormat = null,
                        orientationDegrees = orientationHintDegrees,
                        includeAudio = false
                    )
                }

                muxResult.fold(
                    onSuccess = { durationMs ->
                        MediaStoreVideoSaver.saveTempVideoToGallery(
                            context = context,
                            tempFile = tempFile,
                            durationMs = durationMs
                        )
                    },
                    onFailure = { err ->
                        tempFile.delete()
                        Result.failure(err)
                    }
                )
            }

            val nextState = if (pipelineRunning.get()) RecorderState.BUFFERING else RecorderState.INITIALIZING
            currentState = nextState
            _telemetry.update {
                it.copy(
                    state = nextState,
                    recordingElapsedMs = 0L
                )
            }
            onCompleted(result)
        }
        return true
    }

    private fun startTelemetryTicker() {
        tickerJob?.cancel()
        tickerJob = engineScope.launch {
            while (isActive && pipelineRunning.get()) {
                val bufferedMs = circularBuffer.getBufferedDurationMs()
                val elapsed = if (currentState == RecorderState.RECORDING) {
                    (System.currentTimeMillis() - recordingStartWallMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                _telemetry.update {
                    it.copy(
                        bufferedSeconds = (bufferedMs / 1000f).coerceIn(0f, BUFFER_TARGET_SEC),
                        recordingElapsedMs = elapsed
                    )
                }
                delay(200L)
            }
        }
    }

    fun stopPipelines() {
        tickerJob?.cancel()
        tickerJob = null

        val wasRunning = pipelineRunning.getAndSet(false)
        synchronized(recordingLock) {
            liveChannel?.close()
            liveChannel = null
            collectorJob?.cancel()
            collectorJob = null
            activeSnapshot = null
            collectedLivePackets.clear()
            collectedLiveBytes = 0L
        }

        if (!wasRunning) {
            synchronized(pipelineLock) {
                releaseHardwareLocked()
            }
            return
        }

        val vThread: Thread?
        val aInThread: Thread?
        val aOutThread: Thread?
        synchronized(pipelineLock) {
            vThread = videoDrainThread
            aInThread = audioCaptureThread
            aOutThread = audioDrainThread
        }

        val latch = surfaceDoneLatch
        surfaceDoneLatch = null
        runCatching { latch?.await(450L, TimeUnit.MILLISECONDS) }
        runCatching { aInThread?.interrupt() }
        runCatching { vThread?.join(1_500L) }
        runCatching { aInThread?.join(1_000L) }
        runCatching { aOutThread?.join(1_000L) }

        synchronized(pipelineLock) {
            releaseHardwareLocked()
            currentState = RecorderState.INITIALIZING
            _telemetry.update {
                it.copy(
                    state = RecorderState.INITIALIZING,
                    bufferedSeconds = 0f,
                    recordingElapsedMs = 0L
                )
            }
        }
    }

    private fun releaseHardwareLocked() {
        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.reset() }
        runCatching { videoCodec?.release() }
        videoCodec = null
        activeVideoCodecName = null

        runCatching { encoderInputSurface?.release() }
        encoderInputSurface = null

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.reset() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        videoDrainThread = null
        audioCaptureThread = null
        audioDrainThread = null
    }

    fun pauseAudioCapture() {
        synchronized(pipelineLock) {
            if (audioRecord == null && audioCodec == null) return // Já está pausado
            
            // Para a thread de captura e libera o microfone
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            
            runCatching { audioCodec?.stop() }
            runCatching { audioCodec?.release() }
            audioCodec = null
            
            _telemetry.update { it.copy(audioActive = false) }
            Log.d(TAG, "Áudio pausado para liberar o microfone ao SpeechRecognizer")
        }
    }

    fun resumeAudioCapture() {
        synchronized(pipelineLock) {
            if (!pipelineRunning.get()) return
            if (audioRecord != null) return // Já está rodando
            
            // Re-inicia o pipeline de áudio
            startAudioPipelineLocked()
            Log.d(TAG, "Áudio retomado no gravador")
        }
    }

        @Volatile
    private var isAudioPausedForVoice = false

    fun pauseAudioForVoice() {
        synchronized(pipelineLock) {
            if (isAudioPausedForVoice) return
            isAudioPausedForVoice = true
            
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            
            runCatching { audioCodec?.stop() }
            runCatching { audioCodec?.release() }
            audioCodec = null
            
            _telemetry.update { it.copy(audioActive = false) }
            android.util.Log.d(TAG, "Áudio pausado para o SpeechRecognizer usar o microfone")
        }
    }

    fun resumeAudioAfterVoice() {
        synchronized(pipelineLock) {
            if (!isAudioPausedForVoice) return
            isAudioPausedForVoice = false
            
            if (pipelineRunning.get()) {
                startAudioPipelineLocked()
                android.util.Log.d(TAG, "Áudio retomado após o comando de voz")
            }
        }
    }

    fun release() {
        stopPipelines()
        surfaceExecutor.shutdownNow()
    }
}

private object Mp4MuxerSession {

    fun write(
        packets: List<EncodedPacket>,
        outputFile: File,
        videoFormat: MediaFormat,
        audioFormat: MediaFormat?,
        orientationDegrees: Int,
        includeAudio: Boolean
    ): Result<Long> = runCatching {
        val keyIdx = packets.indexOfFirst { it.isVideoKeyFrame }
        require(keyIdx >= 0) { "Nenhum quadro-chave de vídeo encontrado" }

        val trimmed = packets.subList(keyIdx, packets.size)
        val basePtsUs = trimmed.first().ptsUs

        // Filtra, deduplica e ordena estritamente por trilha antes de tocar no MediaMuxer
        val videoPackets = ArrayList<EncodedPacket>(trimmed.size)
        val audioPackets = ArrayList<EncodedPacket>(trimmed.size)
        var lastSrcVideoPts = -1L
        var lastSrcAudioPts = -1L

        for (pkt in trimmed) {
            if (pkt.data.isEmpty() || pkt.ptsUs < basePtsUs) continue
            when (pkt.trackType) {
                MediaTrackType.VIDEO -> {
                    if (pkt.ptsUs > lastSrcVideoPts) {
                        videoPackets.add(pkt)
                        lastSrcVideoPts = pkt.ptsUs
                    }
                }
                MediaTrackType.AUDIO -> {
                    if (includeAudio && pkt.ptsUs > lastSrcAudioPts) {
                        audioPackets.add(pkt)
                        lastSrcAudioPts = pkt.ptsUs
                    }
                }
            }
        }

        require(videoPackets.size >= 2) { "Amostras de vídeo insuficientes para salvar MP4" }
        require(videoFormat.containsKey("csd-0")) { "Formato de vídeo sem CSD para MP4" }

        val validAudioTrack = includeAudio &&
            audioFormat != null &&
            audioFormat.containsKey("csd-0") &&
            audioPackets.size >= 4 &&
            (audioPackets.last().ptsUs - audioPackets.first().ptsUs) >= 50_000L

        val normalizedOrientation = ((((orientationDegrees % 360) + 360) % 360 + 45) / 90 * 90) % 360

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var lastVideoOutPtsUs = -1L
        var lastAudioOutPtsUs = -1L
        var muxerStarted = false
        var muxerStopped = false

        try {
            muxer.setOrientationHint(normalizedOrientation)
            val videoTrackIndex = muxer.addTrack(videoFormat)
            val audioTrackIndex = if (validAudioTrack) {
                muxer.addTrack(audioFormat!!)
            } else {
                -1
            }
            muxer.start()
            muxerStarted = true

            val bufferInfo = MediaCodec.BufferInfo()
            var reusableDirect = ByteBuffer.allocateDirect(512 * 1024)

            fun writeSample(trackIndex: Int, bytes: ByteArray, ptsUs: Long, flags: Int) {
                if (bytes.size > reusableDirect.capacity()) {
                    reusableDirect = ByteBuffer.allocateDirect(max(bytes.size, reusableDirect.capacity() * 2))
                }
                reusableDirect.clear()
                reusableDirect.put(bytes)
                reusableDirect.flip()
                bufferInfo.set(0, bytes.size, ptsUs, flags)
                muxer.writeSampleData(trackIndex, reusableDirect, bufferInfo)
            }

            // Intercala vídeo e áudio em ordem cronológica mantendo monotonicidade rigorosa por trilha
            var vi = 0
            var ai = 0
            while (vi < videoPackets.size || (audioTrackIndex >= 0 && ai < audioPackets.size)) {
                val takeVideo = when {
                    audioTrackIndex < 0 || ai >= audioPackets.size -> true
                    vi >= videoPackets.size -> false
                    else -> videoPackets[vi].ptsUs <= audioPackets[ai].ptsUs
                }

                if (takeVideo) {
                    val pkt = videoPackets[vi++]
                    val rel = (pkt.ptsUs - basePtsUs).coerceAtLeast(0L)
                    val outPts = if (lastVideoOutPtsUs < 0L) rel else max(rel, lastVideoOutPtsUs + 1_000L)
                    lastVideoOutPtsUs = outPts
                    val flags = if (pkt.isVideoKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    writeSample(videoTrackIndex, pkt.data, outPts, flags)
                } else {
                    val pkt = audioPackets[ai++]
                    val rel = (pkt.ptsUs - basePtsUs).coerceAtLeast(0L)
                    val outPts = if (lastAudioOutPtsUs < 0L) rel else max(rel, lastAudioOutPtsUs + 1L)

                    lastAudioOutPtsUs = outPts
                    writeSample(audioTrackIndex, pkt.data, outPts, 0)
                }
            }

            if (muxerStarted && !muxerStopped) {
                muxer.stop()
                muxerStopped = true
            }
            (max(lastVideoOutPtsUs, 0L) / 1_000L).coerceAtLeast(0L)
        } catch (t: Throwable) {
            outputFile.delete()
            throw t
        } finally {
            runCatching { muxer.release() }
        }
    }
}
