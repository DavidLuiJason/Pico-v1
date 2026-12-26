package com.pico.companion.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Genuine on-device speech-to-text component for PICO Android.
 *
 * Strategy:
 *  - On Android 12+ (API 31+), verifies `SpeechRecognizer.isOnDeviceRecognitionAvailable(context)`
 *    and creates `SpeechRecognizer.createOnDeviceSpeechRecognizer(context)`.
 *  - On Android 8–11 (API 26–30), Android does not guarantee an on-device system recognizer API;
 *    this class checks whether an optional local STT model is installed via [VoiceModelManager].
 *    It NEVER silently falls back to a network-dependent SpeechRecognizer while claiming offline mode.
 *
 * Must manage SpeechRecognizer instances on the main Looper per Android contract;
 * heavy model work belongs off the main thread.
 */
class OfflineSpeechRecognizer(
    private val context: Context,
    private val voiceModelManager: VoiceModelManager
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var activeSessionId: Long = 0L

    private val _state = MutableStateFlow(VoiceConversationState.READY)
    val state: StateFlow<VoiceConversationState> = _state.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var onFinalTranscript: ((String) -> Unit)? = null

    fun hasMicrophonePermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun checkAvailability(): OfflineSpeechAvailability {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val onDeviceAvailable = runCatching {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            }.getOrDefault(false)

            if (onDeviceAvailable) {
                return OfflineSpeechAvailability(
                    available = true,
                    engineName = "Android On-Device SpeechRecognizer (API ${Build.VERSION.SDK_INT})",
                    isOnDevice = true,
                    detail = "On-device speech recognition is supported by this Android device. Language packs must be installed locally."
                )
            }
        }

        val localModel = voiceModelManager.getInstalledSttModel()
        if (localModel != null) {
            return OfflineSpeechAvailability(
                available = false,
                engineName = "Local STT Model (${localModel.displayName})",
                isOnDevice = true,
                detail = "A local model file is present, but native runtime inference decoding (e.g., Vosk/Sherpa-ONNX) is not bundled in this build yet."
            )
        }

        return OfflineSpeechAvailability(
            available = false,
            engineName = "None available offline",
            isOnDevice = false,
            detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "This device does not report an on-device speech recognition service and no offline STT model is installed. PICO will not silently use a cloud recognizer."
            } else {
                "Android ${Build.VERSION.RELEASE} (below API 31) does not provide SpeechRecognizer.createOnDeviceSpeechRecognizer. Install a supported local STT engine/model to transcribe offline."
            }
        )
    }

    fun startListening(
        locale: Locale = Locale.getDefault(),
        onResult: (String) -> Unit
    ) {
        _lastError.value = null
        _partialTranscript.value = ""

        if (!hasMicrophonePermission()) {
            _state.value = VoiceConversationState.PERMISSION_REQUIRED
            _lastError.value = "Microphone permission is required to listen."
            return
        }

        val availability = checkAvailability()
        if (!availability.available || !availability.isOnDevice) {
            _state.value = VoiceConversationState.ERROR
            _lastError.value = availability.detail
            return
        }

        onFinalTranscript = onResult
        val sessionId = ++activeSessionId

        mainHandler.post {
            if (sessionId != activeSessionId) return@post
            try {
                destroyInternal()

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    _state.value = VoiceConversationState.ERROR
                    _lastError.value = "On-device SpeechRecognizer requires Android 12 (API 31) or higher."
                    return@post
                }

                val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
                recognizer = sr
                sr.setRecognitionListener(createListener(sessionId))

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }

                _state.value = VoiceConversationState.LISTENING
                sr.startListening(intent)
            } catch (err: Exception) {
                _state.value = VoiceConversationState.ERROR
                _lastError.value = "Could not start on-device listening: ${err.message ?: "unknown error"}."
                destroyInternal()
            }
        }
    }

    fun cancelListening() {
        activeSessionId++
        onFinalTranscript = null
        _partialTranscript.value = ""
        mainHandler.post {
            runCatching { recognizer?.cancel() }
            destroyInternal()
            if (_state.value == VoiceConversationState.LISTENING) {
                _state.value = VoiceConversationState.READY
            }
        }
    }

    fun markPermissionRequired() {
        _state.value = VoiceConversationState.PERMISSION_REQUIRED
        _lastError.value = "Microphone permission was denied. You can allow it in App Settings or keep typing."
    }

    fun clearError() {
        _lastError.value = null
        if (_state.value == VoiceConversationState.ERROR || _state.value == VoiceConversationState.PERMISSION_REQUIRED) {
            _state.value = VoiceConversationState.READY
        }
    }

    fun shutdown() {
        activeSessionId++
        onFinalTranscript = null
        mainHandler.post {
            destroyInternal()
            _state.value = VoiceConversationState.READY
        }
    }

    private fun destroyInternal() {
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun createListener(sessionId: Long): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (sessionId == activeSessionId) _state.value = VoiceConversationState.LISTENING
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (sessionId == activeSessionId) _state.value = VoiceConversationState.PROCESSING
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (sessionId != activeSessionId) return
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim().orEmpty()
            if (best.isNotEmpty()) {
                _partialTranscript.value = best
            }
        }

        override fun onResults(results: Bundle?) {
            if (sessionId != activeSessionId) return
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val transcript = matches?.firstOrNull()?.trim().orEmpty()
            _partialTranscript.value = transcript
            _state.value = VoiceConversationState.READY
            val callback = onFinalTranscript
            onFinalTranscript = null
            destroyInternal()
            if (transcript.isNotEmpty()) {
                callback?.invoke(transcript)
            } else {
                _state.value = VoiceConversationState.ERROR
                _lastError.value = "I did not catch any words. Please try speaking again."
            }
        }

        override fun onError(error: Int) {
            if (sessionId != activeSessionId) return
            onFinalTranscript = null
            destroyInternal()
            _state.value = if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                VoiceConversationState.PERMISSION_REQUIRED
            } else {
                VoiceConversationState.ERROR
            }
            _lastError.value = mapErrorMessage(error)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun mapErrorMessage(errorCode: Int): String = when (errorCode) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission is required for voice input."
        SpeechRecognizer.ERROR_NO_MATCH ->
            "I did not hear a clear command. Please try again or type below."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            "Listening timed out before speech was detected."
        SpeechRecognizer.ERROR_AUDIO ->
            "Audio recording error. Check that another app is not using the microphone."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "The speech recognizer is busy. Wait a moment and try again."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "Offline speech data for this language is not installed on the device."
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Recognition failed because it attempted to use a network service while offline. Check installed on-device language packs."
        else ->
            "Speech recognition could not complete (code $errorCode)."
    }
}
