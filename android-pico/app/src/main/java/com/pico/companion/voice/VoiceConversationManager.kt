package com.pico.companion.voice

import android.content.Intent
import com.pico.companion.core.PicoCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch

/**
 * Orchestrates PICO's local-first voice conversation loop:
 *   LISTEN -> TRANSCRIBE LOCALLY -> REVIEW/EDIT -> PROCESS (via PicoCore/SecurityGuard) -> SPEAK LOCALLY.
 *
 * Keeps recognition, synthesis, model registry, and command execution cleanly decoupled.
 * Never bypasses SecurityGuard, ExecutionEngine, or ActionRegistry.
 * Never calls Gemini for capture, transcription, supported local commands, or local TTS.
 */
class VoiceConversationManager(
    private val speechRecognizer: OfflineSpeechRecognizer,
    private val speechOutput: SpeechOutputCoordinator,
    private val voiceModelManager: VoiceModelManager,
    private val picoCore: PicoCore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _draftTranscript = MutableStateFlow("")
    val draftTranscript: StateFlow<String> = _draftTranscript.asStateFlow()

    private val _autoSendAfterTranscription = MutableStateFlow(false)
    val autoSendAfterTranscription: StateFlow<Boolean> = _autoSendAfterTranscription.asStateFlow()

    private val _continuousConversation = MutableStateFlow(false)
    val continuousConversation: StateFlow<Boolean> = _continuousConversation.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    val partialTranscript: StateFlow<String> = speechRecognizer.partialTranscript
    val ttsAvailability: StateFlow<OfflineVoiceAvailability> = speechOutput.availability
    val currentSentenceIndex: StateFlow<Int> = speechOutput.currentIndex
    val totalSentences: StateFlow<Int> = speechOutput.totalSentences

    val conversationState: StateFlow<VoiceConversationState> = combine(
        speechRecognizer.state,
        picoCore.isProcessing,
        speechOutput.state
    ) { recState, isProcessing, ttsState ->
        when {
            recState == VoiceConversationState.PERMISSION_REQUIRED -> VoiceConversationState.PERMISSION_REQUIRED
            recState == VoiceConversationState.LISTENING -> VoiceConversationState.LISTENING
            isProcessing || recState == VoiceConversationState.PROCESSING -> VoiceConversationState.PROCESSING
            ttsState == VoiceConversationState.PAUSED -> VoiceConversationState.PAUSED
            ttsState == VoiceConversationState.SPEAKING -> VoiceConversationState.SPEAKING
            recState == VoiceConversationState.ERROR || ttsState == VoiceConversationState.ERROR -> VoiceConversationState.ERROR
            else -> VoiceConversationState.READY
        }
    }.stateIn(scope, SharingStarted.Eagerly, VoiceConversationState.READY)

    fun hasMicrophonePermission(): Boolean = speechRecognizer.hasMicrophonePermission()

    fun checkOfflineSttAvailability(): OfflineSpeechAvailability = speechRecognizer.checkAvailability()

    fun checkOfflineTtsAvailability(): OfflineVoiceAvailability = speechOutput.configureOfflineVoice()

    fun listModels(): List<VoiceModelDescriptor> = voiceModelManager.listModels()

    fun createInstallVoiceDataIntent(): Intent = speechOutput.createInstallVoiceDataIntent()

    fun setAutoSendAfterTranscription(enabled: Boolean) {
        _autoSendAfterTranscription.value = enabled
    }

    fun setContinuousConversation(enabled: Boolean) {
        _continuousConversation.value = enabled
    }

    fun updateDraftTranscript(text: String) {
        _draftTranscript.value = text
    }

    fun onPermissionDenied() {
        speechRecognizer.markPermissionRequired()
        _statusMessage.value = speechRecognizer.lastError.value
    }

    fun startListening() {
        // Stop active playback cleanly so PICO doesn't transcribe its own voice.
        if (speechOutput.state.value == VoiceConversationState.SPEAKING ||
            speechOutput.state.value == VoiceConversationState.PAUSED
        ) {
            speechOutput.stop()
        }
        _statusMessage.value = null
        speechRecognizer.startListening { transcript ->
            _draftTranscript.value = transcript
            if (_autoSendAfterTranscription.value) {
                submitDraftTranscript(speakReply = true)
            } else {
                _statusMessage.value = "Review or edit what I heard, then tap Send."
            }
        }
    }

    fun cancelListening() {
        speechRecognizer.cancelListening()
        _statusMessage.value = "Listening cancelled."
    }

    fun submitDraftTranscript(speakReply: Boolean = true) {
        val text = _draftTranscript.value.trim()
        if (text.isEmpty()) return
        _draftTranscript.value = ""
        _statusMessage.value = null
        scope.launch {
            picoCore.handleUserInput(text, speakReply = speakReply)
            // Opt-in continuous conversation: only after speech finishes and never while backgrounded.
            if (speechOutput.lastError.value != null) {
                _statusMessage.value = speechOutput.lastError.value
            }
        }
    }

    fun pauseSpeech() {
        speechOutput.pause()
        _statusMessage.value = "Paused at sentence ${speechOutput.currentIndex.value + 1} of ${speechOutput.totalSentences.value.coerceAtLeast(1)}."
    }

    fun resumeSpeech() {
        speechOutput.resume()
        _statusMessage.value = null
    }

    fun stopSpeech() {
        speechOutput.stop()
        _statusMessage.value = null
    }

    fun clearError() {
        speechRecognizer.clearError()
        _statusMessage.value = null
    }

    fun onBackgrounded() {
        // Respect Android foreground/background restrictions: never keep listening in background.
        speechRecognizer.cancelListening()
    }

    fun shutdown() {
        speechRecognizer.shutdown()
        speechOutput.shutdown()
        voiceModelManager.releaseLoadedModel()
    }
}
