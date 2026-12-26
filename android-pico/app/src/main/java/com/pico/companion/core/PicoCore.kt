package com.pico.companion.core

import com.pico.companion.attachments.AttachmentCategory
import com.pico.companion.attachments.PendingAttachment
import com.pico.companion.execution.ExecutionEngine
import com.pico.companion.intelligence.ExternalAiProvider
import com.pico.companion.intelligence.ExternalAiRequest
import com.pico.companion.intelligence.InlineImagePayload
import com.pico.companion.intelligence.OfflineIntelligenceEngine
import com.pico.companion.learning.LearningEngine
import com.pico.companion.memory.ConversationEntity
import com.pico.companion.memory.MediaAssetEntity
import com.pico.companion.memory.MessageEntity
import com.pico.companion.memory.PicoDatabase
import com.pico.companion.network.ConnectivityObserver
import com.pico.companion.network.NetworkState
import com.pico.companion.security.SecurityGuard
import com.pico.companion.voice.VoiceCoordinator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class PendingConfirmation(
    val action: ProposedAction,
    val prompt: String
)

/**
 * Central application coordinator for PICO.
 * Always prioritizes local offline execution before contacting any external AI provider.
 */
class PicoCore(
    private val database: PicoDatabase,
    private val offlineEngine: OfflineIntelligenceEngine,
    private val externalAiProvider: ExternalAiProvider,
    private val executionEngine: ExecutionEngine,
    private val securityGuard: SecurityGuard,
    private val learningEngine: LearningEngine,
    private val connectivityObserver: ConnectivityObserver,
    private val voiceCoordinator: VoiceCoordinator
) {
    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    val networkState: StateFlow<NetworkState> = connectivityObserver.state

    suspend fun initialize() {
        connectivityObserver.start()
        learningEngine.pruneOldCandidates()
        if (_activeConversationId.value == null) {
            startNewConversation()
        }
    }

    fun observeMessages(conversationId: String): Flow<List<MessageEntity>> {
        return database.conversationDao().observeMessages(conversationId)
    }

    suspend fun nextMediaAssetId(): String {
        val count = database.mediaAssetDao().count()
        return "PICO_MEDIA_${String.format("%06d", count + 1)}"
    }

    suspend fun startNewConversation(): String {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        database.conversationDao().upsert(
            ConversationEntity(id = id, title = "New conversation", createdAt = now, updatedAt = now)
        )
        _activeConversationId.value = id
        return id
    }

    suspend fun handleUserInput(rawInput: String, speakReply: Boolean = false) {
        handleUserInputWithAttachments(
            rawInput = rawInput,
            attachments = emptyList(),
            inlineImages = emptyList(),
            speakReply = speakReply
        )
    }

    suspend fun handleUserInputWithAttachments(
        rawInput: String,
        attachments: List<PendingAttachment>,
        inlineImages: List<InlineImagePayload>,
        speakReply: Boolean = false
    ) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return

        val convId = _activeConversationId.value ?: startNewConversation()
        val attachmentLabel = if (attachments.isNotEmpty()) {
            attachments.joinToString("\n") { "[${it.assetId}] ${it.displayName} (${it.category.name})" }
        } else {
            ""
        }
        val effectiveUserText = if (trimmed.isNotEmpty()) trimmed else "Please inspect the attached file(s)."
        val displayUserText = if (attachmentLabel.isNotEmpty()) {
            "$effectiveUserText\n$attachmentLabel"
        } else {
            effectiveUserText
        }
        val safeHistoryText = securityGuard.redactSensitiveText(effectiveUserText)
        saveMessage(convId, "user", securityGuard.redactSensitiveText(displayUserText), "local")

        // Persist attachment metadata to Room media_assets table with stable PICO_MEDIA IDs.
        val now = System.currentTimeMillis()
        attachments.forEach { att ->
            database.mediaAssetDao().upsert(
                MediaAssetEntity(
                    assetId = att.assetId,
                    uriReference = att.uriString,
                    mediaType = att.mimeType.ifBlank { att.category.name.lowercase() },
                    description = att.summaryNote.ifBlank { att.displayName },
                    tags = att.category.name.lowercase(),
                    conversationId = convId,
                    createdAt = now
                )
            )
        }

        _isProcessing.value = true
        try {
            // 1. Critical operations are never delegated to external AI.
            if (securityGuard.isCriticalRequest(effectiveUserText)) {
                securityGuard.logEvent("security", RiskLevel.CRITICAL, "Blocked sensitive financial/auth request", "blocked")
                val msg = "For your safety, I do not handle banking, payments, passwords, or security codes automatically. Please open the app directly and complete it yourself."
                saveMessage(convId, "assistant", msg, "local")
                if (speakReply) voiceCoordinator.speak(msg)
                return
            }

            // 2. Local-first intelligence engine handles plain commands offline when no attachments are included.
            if (attachments.isEmpty()) {
                val localAction = offlineEngine.classify(effectiveUserText)
                if (localAction != null) {
                    val result = executionEngine.execute(localAction, userConfirmed = false)
                    if (result.outcome == ExecutionOutcome.NEEDS_CONFIRMATION && result.pendingAction != null) {
                        _pendingConfirmation.value = PendingConfirmation(result.pendingAction, result.userMessage)
                    } else {
                        learningEngine.observeAndRecord(effectiveUserText, localAction.actionId, localAction.arguments, RiskLevel.LOW)
                    }
                    saveMessage(convId, "assistant", result.userMessage, "local")
                    if (speakReply) voiceCoordinator.speak(result.userMessage)
                    return
                }
            }

            // Build local extracted document context (never uploads raw large binary files).
            val docContext = attachments
                .filter { it.extractedText.isNotBlank() || it.summaryNote.isNotBlank() }
                .joinToString("\n\n") { att ->
                    val header = "=== ${att.assetId}: ${att.displayName} (${att.category.name}, ${att.status.name}) ==="
                    val body = if (att.extractedText.isNotBlank()) att.extractedText else att.summaryNote
                    "$header\n$body"
                }
                .take(12_000)
                .ifBlank { null }

            // 3. Online assistance only when validated internet exists.
            if (connectivityObserver.currentNetworkState() != NetworkState.VALIDATED_INTERNET) {
                val msg = if (attachments.isNotEmpty()) {
                    val localNotes = attachments.joinToString("\n") { "• ${it.displayName}: ${it.summaryNote.ifBlank { "Saved locally as ${it.assetId}." }}" }
                    "You are offline right now. I saved and inspected your file(s) locally:\n$localNotes\nConnect to the internet if you want deeper online analysis."
                } else {
                    "You are offline right now, so I can help with calculations, volume, flashlight, opening apps, contacts, battery, and reading your saved text. Connect to the internet when you want broader help."
                }
                saveMessage(convId, "assistant", msg, "local")
                if (speakReply) voiceCoordinator.speak(msg)
                return
            }

            val aiResponse = externalAiProvider.requestAssistance(
                ExternalAiRequest(
                    userMessage = safeHistoryText,
                    images = inlineImages,
                    documentContext = docContext
                )
            )
            if (aiResponse.error != null) {
                saveMessage(convId, "assistant", aiResponse.error, "external")
                return
            }

            if (aiResponse.replyText.isNotBlank()) {
                saveMessage(convId, "assistant", aiResponse.replyText, "external")
                if (speakReply) voiceCoordinator.speak(aiResponse.replyText)
            }

            aiResponse.proposedActions.firstOrNull()?.let { proposal ->
                val result = executionEngine.execute(proposal, userConfirmed = false)
                if (result.outcome == ExecutionOutcome.NEEDS_CONFIRMATION && result.pendingAction != null) {
                    _pendingConfirmation.value = PendingConfirmation(result.pendingAction, result.userMessage)
                } else {
                    saveMessage(convId, "assistant", result.userMessage, "local")
                }
            }
        } finally {
            _isProcessing.value = false
        }
    }

    suspend fun confirmPendingAction(approved: Boolean) {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        val convId = _activeConversationId.value ?: return
        if (!approved) {
            saveMessage(convId, "assistant", "Okay, I cancelled that action.", "local")
            return
        }
        val result = executionEngine.execute(pending.action, userConfirmed = true)
        saveMessage(convId, "assistant", result.userMessage, "local")
    }

    private suspend fun saveMessage(conversationId: String, role: String, content: String, source: String) {
        database.conversationDao().insertMessage(
            MessageEntity(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                role = role,
                content = content,
                source = source,
                createdAt = System.currentTimeMillis()
            )
        )
    }
}
