package com.example.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.widget.Toast
import java.text.Normalizer

enum class VoiceCommand {
    START_RECORDING,
    STOP_RECORDING
}

data class VoiceStatus(
    val isAvailable: Boolean = true,
    val isListening: Boolean = false,
    val lastHeardText: String? = null,
    val lastErrorMessage: String? = null
)

class VoiceCommandListener(
    private val context: Context,
    private val onCommandDetected: (VoiceCommand, String) -> Unit,
    private val onStatusChanged: (VoiceStatus) -> Unit
) {
    companion object {
        private const val TAG = "OkCamVoice"
        private const val COMMAND_COOLDOWN_MS = 1600L

        internal fun parseVoiceCommand(rawText: String): VoiceCommand? {
            val normalized = Normalizer.normalize(rawText.lowercase().trim(), Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .replace(Regex("[^a-z0-9\\s]"), " ")
            val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null

            if (tokens.any { it == "parar" || it == "pare" || it == "stop" }) {
                return VoiceCommand.STOP_RECORDING
            }
            if (tokens.any { it == "gravar" || it == "grava" || it == "record" }) {
                return VoiceCommand.START_RECORDING
            }
            return null
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var shouldRun = false
    private var preferOffline = false
    private var consecutiveErrors = 0
    private var lastTriggeredCommand: VoiceCommand? = null
    private var lastTriggeredTimeMs = 0L

    private val restartRunnable = Runnable {
        if (shouldRun) startListeningInternal()
    }

    private var currentStatus = VoiceStatus(
        isAvailable = SpeechRecognizer.isRecognitionAvailable(context)
    )



    fun start() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                currentStatus = currentStatus.copy(isAvailable = false, isListening = false)
                onStatusChanged(currentStatus)
                return@post
            }
            if (shouldRun) return@post
            shouldRun = true
            consecutiveErrors = 0
            startListeningInternal()
        }
    }

    fun stop() {
        mainHandler.post {
            shouldRun = false
            mainHandler.removeCallbacks(restartRunnable)
            destroyRecognizer()
            currentStatus = currentStatus.copy(isListening = false)
            onStatusChanged(currentStatus)
        }
    }

    private fun startListeningInternal() {
        if (!shouldRun) return
        mainHandler.removeCallbacks(restartRunnable)

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(createListener())
            }
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false) // Força online
            
            // 👇 DÁ 3 SEGUNDOS DE TEMPO PARA VOCÊ FALAR E MAIS TEMPO PARA PROCESSAR
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }


        runCatching {
            speechRecognizer?.startListening(intent)
            currentStatus = currentStatus.copy(isAvailable = true, isListening = true, lastErrorMessage = null)
            onStatusChanged(currentStatus)
        }.onFailure { e ->
            scheduleRestart(delayMs = 700L, recreate = true)
        }
    }

    private fun scheduleRestart(delayMs: Long, recreate: Boolean = false) {
        if (!shouldRun) return
        mainHandler.removeCallbacks(restartRunnable)
        if (recreate) destroyRecognizer()
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun destroyRecognizer() {
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    private fun createListener(): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
            currentStatus = currentStatus.copy(isListening = true, lastErrorMessage = null)
            onStatusChanged(currentStatus)
        }

        override fun onBeginningOfSpeech() {
        }
        
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        
        override fun onEndOfSpeech() {
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val first = matches?.firstOrNull() ?: ""
            if (first.isNotBlank()) {
            }
            processMatches(matches)
        }

        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val first = matches?.firstOrNull() ?: "nada"
            processMatches(matches)
            scheduleRestart(delayMs = 150L, recreate = false)
        }

        override fun onError(error: Int) {
            consecutiveErrors++
            val errorName = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO (Mic Ocupado)"
                SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "SEM PERMISSÃO"
                SpeechRecognizer.ERROR_NETWORK -> "ERRO DE REDE"
                SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "TIMEOUT"
                else -> "ERRO $error"
            }
           
            val needsRecreate = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_AUDIO

            val delayMs = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 2000L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1000L
                else -> (400L * consecutiveErrors.coerceAtMost(4))
            }

            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                shouldRun = false
                currentStatus = currentStatus.copy(isListening = false)
                onStatusChanged(currentStatus)
                return
            }

            scheduleRestart(delayMs = delayMs, recreate = needsRecreate)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun processMatches(matches: ArrayList<String>?) {
        if (matches.isNullOrEmpty()) return
        val firstMatch = matches.firstOrNull()?.takeIf { it.isNotBlank() } ?: return
        currentStatus = currentStatus.copy(lastHeardText = firstMatch)
        onStatusChanged(currentStatus)

        for (candidate in matches) {
            val command = parseVoiceCommand(candidate) ?: continue
            val now = System.currentTimeMillis()
            if (command == lastTriggeredCommand && (now - lastTriggeredTimeMs) < COMMAND_COOLDOWN_MS) {
                return
            }
            lastTriggeredCommand = command
            lastTriggeredTimeMs = now
            onCommandDetected(command, candidate)
            return
        }
    }
}