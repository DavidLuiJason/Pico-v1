package com.pico.companion.ui

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.pico.companion.R
import com.pico.companion.attachments.AttachmentCategory
import com.pico.companion.attachments.AttachmentClassifier
import com.pico.companion.attachments.AttachmentProcessingStatus
import com.pico.companion.attachments.DocumentIntelligenceEngine
import com.pico.companion.attachments.MediaAnalysisEngine
import com.pico.companion.attachments.PendingAttachment
import com.pico.companion.core.PicoCore
import com.pico.companion.developer.DeveloperGestureDetector
import com.pico.companion.intelligence.InlineImagePayload
import com.pico.companion.voice.SpeechOutputCoordinator
import com.pico.companion.voice.VoiceConversationManager
import com.pico.companion.voice.VoiceConversationState
import com.pico.companion.voice.VoiceModelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Primary accessible conversation screen for PICO Android.
 * Deliberately free of developer telemetry, routing JSON, or technical clutter.
 * Hidden Developer Settings gesture uses silent DeveloperGestureDetector (8 taps, 2000ms / 500ms).
 * Keeps the navigation drawer strictly to 5 everyday items; Voices & Offline Models opens from Settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PicoMainScreen(
    picoCore: PicoCore,
    voiceManager: VoiceConversationManager,
    speechOutput: SpeechOutputCoordinator,
    voiceModelManager: VoiceModelManager,
    documentEngine: DocumentIntelligenceEngine,
    mediaEngine: MediaAnalysisEngine
) {
    val context = LocalContext.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val activeConvId by picoCore.activeConversationId.collectAsState()
    val messagesFlow = remember(activeConvId) {
        activeConvId?.let { picoCore.observeMessages(it) } ?: flowOf(emptyList())
    }
    val messages by messagesFlow.collectAsState(initial = emptyList())
    val pending by picoCore.pendingConfirmation.collectAsState()
    val isProcessing by picoCore.isProcessing.collectAsState()
    val voiceState by voiceManager.conversationState.collectAsState()
    val draftTranscript by voiceManager.draftTranscript.collectAsState()
    val partialTranscript by voiceManager.partialTranscript.collectAsState()
    val statusMessage by voiceManager.statusMessage.collectAsState()
    val ttsAvailability by voiceManager.ttsAvailability.collectAsState()
    val currentSentence by voiceManager.currentSentenceIndex.collectAsState()
    val totalSentences by voiceManager.totalSentences.collectAsState()

    var showDeveloperSettings by remember { mutableStateOf(false) }
    var showVoiceSettings by remember { mutableStateOf(false) }
    var showAttachMenu by remember { mutableStateOf(false) }
    var pendingAttachments by remember { mutableStateOf<List<PendingAttachment>>(emptyList()) }
    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    var attachmentNotice by remember { mutableStateOf<String?>(null) }
    var logoTapTimestamps by remember { mutableStateOf(DeveloperGestureDetector.reset()) }

    fun ingestUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        attachmentNotice = null
        scope.launch {
            for (uri in uris) {
                val (displayName, sizeBytes) = withContext(Dispatchers.IO) {
                    queryFileMeta(context, uri)
                }
                val mimeType = context.contentResolver.getType(uri).orEmpty()
                val category = AttachmentClassifier.classify(mimeType, displayName)
                val assetId = picoCore.nextMediaAssetId()

                val initial = PendingAttachment(
                    assetId = assetId,
                    uriString = uri.toString(),
                    displayName = displayName,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    category = category,
                    status = AttachmentProcessingStatus.PROCESSING,
                    summaryNote = "Inspecting locally…"
                )
                pendingAttachments = pendingAttachments + initial

                val processed = when (category) {
                    AttachmentCategory.DOCUMENT, AttachmentCategory.ARCHIVE -> {
                        val result = documentEngine.extract(uri, displayName, mimeType)
                        initial.copy(
                            status = result.status,
                            extractedText = result.extractedText,
                            summaryNote = result.summaryNote,
                            metadata = result.metadata
                        )
                    }
                    AttachmentCategory.VIDEO -> {
                        val meta = mediaEngine.inspectMedia(uri, isVideo = true)
                        initial.copy(
                            status = AttachmentProcessingStatus.EXTRACTED,
                            summaryNote = meta.humanSummary
                        )
                    }
                    AttachmentCategory.AUDIO -> {
                        val meta = mediaEngine.inspectMedia(uri, isVideo = false)
                        initial.copy(
                            status = AttachmentProcessingStatus.UNSUPPORTED_PARSER,
                            summaryNote = meta.humanSummary
                        )
                    }
                    AttachmentCategory.IMAGE -> {
                        initial.copy(
                            status = AttachmentProcessingStatus.ATTACHED,
                            summaryNote = "Image ready (${formatReadableSize(sizeBytes)}). Will analyze when sent online."
                        )
                    }
                    AttachmentCategory.OTHER -> {
                        initial.copy(
                            status = AttachmentProcessingStatus.UNSUPPORTED_PARSER,
                            summaryNote = "Attached safely (${formatReadableSize(sizeBytes)}). No local text parser for this type."
                        )
                    }
                }

                pendingAttachments = pendingAttachments.map {
                    if (it.assetId == assetId) processed else it
                }
            }
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceManager.startListening()
        } else {
            voiceManager.onPermissionDenied()
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUri
        pendingCameraUri = null
        if (success && uri != null) {
            ingestUris(listOf(uri))
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val uri = createTempCaptureUri(context)
            if (uri != null) {
                pendingCameraUri = uri
                takePictureLauncher.launch(uri)
            } else {
                attachmentNotice = "Could not create a temporary camera file."
            }
        } else {
            attachmentNotice = "Camera permission is required to take a picture."
        }
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 5)
    ) { uris -> ingestUris(uris) }

    val pickVideosLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 3)
    ) { uris -> ingestUris(uris) }

    val openDocumentsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> ingestUris(uris) }

    fun submitMessage() {
        val text = draftTranscript.trim()
        val atts = pendingAttachments
        if (text.isEmpty() && atts.isEmpty()) return

        voiceManager.updateDraftTranscript("")
        pendingAttachments = emptyList()
        attachmentNotice = null

        scope.launch {
            val inlineImages = withContext(Dispatchers.IO) {
                atts.filter { it.category == AttachmentCategory.IMAGE }
                    .take(3)
                    .mapNotNull { encodeImageForProxy(context, Uri.parse(it.uriString)) }
            }
            picoCore.handleUserInputWithAttachments(
                rawInput = text,
                attachments = atts,
                inlineImages = inlineImages,
                speakReply = true
            )
        }
    }

    // Always reset the hidden gesture sequence when the drawer closes.
    LaunchedEffect(drawerState.isOpen) {
        if (!drawerState.isOpen) {
            logoTapTimestamps = DeveloperGestureDetector.reset()
        }
    }

    if (showDeveloperSettings) {
        DeveloperSettingsScreen(onBack = { showDeveloperSettings = false })
        return
    }

    if (showVoiceSettings) {
        VoiceManagementScreen(
            speechOutput = speechOutput,
            modelManager = voiceModelManager,
            onBack = { showVoiceSettings = false }
        )
        return
    }

    fun closeDrawerAndResetGesture() {
        logoTapTimestamps = DeveloperGestureDetector.reset()
        scope.launch { drawerState.close() }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Silent, discreet 8-tap gesture — zero hints, zero counters, zero announcements.
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            val result = DeveloperGestureDetector.registerTap(
                                previousTimestamps = logoTapTimestamps,
                                nowMs = System.currentTimeMillis()
                            )
                            logoTapTimestamps = result.timestamps
                            if (result.triggered) {
                                logoTapTimestamps = DeveloperGestureDetector.reset()
                                showDeveloperSettings = true
                                scope.launch { drawerState.close() }
                            }
                        }
                    )
                    Spacer(Modifier.height(16.dp))
                    NavigationDrawerItem(
                        label = { Text("New conversation") },
                        selected = false,
                        onClick = {
                            logoTapTimestamps = DeveloperGestureDetector.reset()
                            pendingAttachments = emptyList()
                            scope.launch {
                                picoCore.startNewConversation()
                                drawerState.close()
                            }
                        }
                    )
                    NavigationDrawerItem(
                        label = { Text("Conversation history") },
                        selected = false,
                        onClick = { closeDrawerAndResetGesture() }
                    )
                    NavigationDrawerItem(
                        label = { Text("My files and media") },
                        selected = false,
                        onClick = { closeDrawerAndResetGesture() }
                    )
                    NavigationDrawerItem(
                        label = { Text("Settings") },
                        selected = false,
                        onClick = {
                            logoTapTimestamps = DeveloperGestureDetector.reset()
                            showVoiceSettings = true
                            scope.launch { drawerState.close() }
                        }
                    )
                    NavigationDrawerItem(
                        label = { Text("Help") },
                        selected = false,
                        onClick = { closeDrawerAndResetGesture() }
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        stringResource(R.string.dedication_line),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.creator_credit),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.ai_credit),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_name)) },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = "Open menu")
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (messages.isEmpty()) {
                        item {
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text(
                                    text = "Hello. Tell me what you would like to do, such as turning on the flashlight, checking the battery, doing a quick calculation, or tap + to attach photos and documents.",
                                    modifier = Modifier.padding(16.dp),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }
                        }
                    } else {
                        items(messages, key = { it.id }) { msg ->
                            val isUser = msg.role == "user"
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                            ) {
                                Surface(
                                    color = if (isUser) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    shape = RoundedCornerShape(16.dp)
                                ) {
                                    Text(
                                        text = msg.content,
                                        modifier = Modifier.padding(14.dp),
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                }
                            }
                        }
                    }

                    if (voiceState == VoiceConversationState.LISTENING && partialTranscript.isNotBlank()) {
                        item {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Hearing: $partialTranscript",
                                    modifier = Modifier.padding(14.dp),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                }

                pending?.let { confirmation ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(confirmation.prompt, style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = { scope.launch { picoCore.confirmPendingAction(true) } }) {
                                    Text("Confirm")
                                }
                                OutlinedButton(onClick = { scope.launch { picoCore.confirmPendingAction(false) } }) {
                                    Text("Cancel")
                                }
                            }
                        }
                    }
                }

                // Clear, honest voice state & playback bar
                val showVoiceBar = voiceState != VoiceConversationState.READY ||
                    !statusMessage.isNullOrBlank() ||
                    ttsAvailability.missingData

                if (showVoiceBar) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                val label = when (voiceState) {
                                    VoiceConversationState.READY -> statusMessage ?: "Ready"
                                    VoiceConversationState.LISTENING -> "Listening (on-device)…"
                                    VoiceConversationState.PROCESSING -> "Processing…"
                                    VoiceConversationState.SPEAKING ->
                                        if (totalSentences > 1) "Speaking (${currentSentence + 1}/$totalSentences)"
                                        else "Speaking"
                                    VoiceConversationState.PAUSED ->
                                        if (totalSentences > 1) "Paused (${currentSentence + 1}/$totalSentences)"
                                        else "Paused"
                                    VoiceConversationState.ERROR -> statusMessage ?: "Voice error"
                                    VoiceConversationState.PERMISSION_REQUIRED -> statusMessage ?: "Microphone permission required"
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f)
                                )

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (voiceState == VoiceConversationState.LISTENING) {
                                        TextButton(onClick = { voiceManager.cancelListening() }) {
                                            Text("Cancel")
                                        }
                                    }
                                    if (voiceState == VoiceConversationState.SPEAKING) {
                                        IconButton(onClick = { voiceManager.pauseSpeech() }) {
                                            Icon(Icons.Default.Pause, contentDescription = "Pause speech")
                                        }
                                        IconButton(onClick = { voiceManager.stopSpeech() }) {
                                            Icon(Icons.Default.Stop, contentDescription = "Stop speech")
                                        }
                                    }
                                    if (voiceState == VoiceConversationState.PAUSED) {
                                        IconButton(onClick = { voiceManager.resumeSpeech() }) {
                                            Icon(Icons.Default.PlayArrow, contentDescription = "Resume speech")
                                        }
                                        IconButton(onClick = { voiceManager.stopSpeech() }) {
                                            Icon(Icons.Default.Stop, contentDescription = "Stop speech")
                                        }
                                    }
                                }
                            }

                            if (ttsAvailability.missingData) {
                                TextButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(voiceManager.createInstallVoiceDataIntent())
                                        }
                                    }
                                ) {
                                    Text("Install offline voice data")
                                }
                            }
                        }
                    }
                }

                attachmentNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }

                // Removable preview chips for pending attachments
                if (pendingAttachments.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(pendingAttachments, key = { it.assetId }) { att ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.width(160.dp)) {
                                        Text(
                                            text = att.displayName,
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${formatReadableSize(att.sizeBytes)} · ${att.status.name.lowercase()}",
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            pendingAttachments = pendingAttachments.filterNot { it.assetId == att.assetId }
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "Remove ${att.displayName}", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                // Input row with visible universal + attachment button
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box {
                        IconButton(
                            onClick = { showAttachMenu = true },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "Attach photo, video, audio, or document")
                        }
                        DropdownMenu(
                            expanded = showAttachMenu,
                            onDismissRequest = { showAttachMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Take a picture") },
                                leadingIcon = { Icon(Icons.Default.CameraAlt, contentDescription = null) },
                                onClick = {
                                    showAttachMenu = false
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Choose image") },
                                leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                                onClick = {
                                    showAttachMenu = false
                                    pickImagesLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Choose video") },
                                leadingIcon = { Icon(Icons.Default.VideoFile, contentDescription = null) },
                                onClick = {
                                    showAttachMenu = false
                                    pickVideosLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                    )
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Choose audio") },
                                leadingIcon = { Icon(Icons.Default.AudioFile, contentDescription = null) },
                                onClick = {
                                    showAttachMenu = false
                                    openDocumentsLauncher.launch(arrayOf("audio/*"))
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Choose document") },
                                leadingIcon = { Icon(Icons.Default.Description, contentDescription = null) },
                                onClick = {
                                    showAttachMenu = false
                                    openDocumentsLauncher.launch(
                                        arrayOf(
                                            "application/pdf",
                                            "text/*",
                                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                            "application/vnd.oasis.opendocument.text",
                                            "application/json",
                                            "application/zip"
                                        )
                                    )
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Browse files") },
                                leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                                onClick = {
                                    showAttachMenu = false
                                    openDocumentsLauncher.launch(arrayOf("*/*"))
                                }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = draftTranscript,
                        onValueChange = { voiceManager.updateDraftTranscript(it) },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Ask PICO or tap mic...") },
                        singleLine = false,
                        maxLines = 3
                    )
                    Spacer(Modifier.width(8.dp))
                    if (draftTranscript.isNotBlank() || pendingAttachments.isNotEmpty()) {
                        IconButton(
                            enabled = !isProcessing,
                            onClick = { submitMessage() },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                        }
                    } else if (voiceState == VoiceConversationState.LISTENING) {
                        IconButton(
                            onClick = { voiceManager.cancelListening() },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Default.MicOff, contentDescription = "Cancel listening")
                        }
                    } else {
                        IconButton(
                            onClick = {
                                if (voiceManager.hasMicrophonePermission()) {
                                    voiceManager.startListening()
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = "Speak to PICO")
                        }
                    }
                }
            }
        }
    }
}

private fun createTempCaptureUri(context: Context): Uri? = runCatching {
    val dir = File(context.cacheDir, "captures").apply { mkdirs() }
    val file = File(dir, "pico_capture_${System.currentTimeMillis()}.jpg")
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
}.getOrNull()

private fun queryFileMeta(context: Context, uri: Uri): Pair<String, Long> {
    var name = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
    var size = 0L
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) cursor.getString(nameIdx)?.let { if (it.isNotBlank()) name = it }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
    }
    return name to size
}

private fun encodeImageForProxy(context: Context, uri: Uri): InlineImagePayload? = runCatching {
    val stream = context.contentResolver.openInputStream(uri) ?: return null
    val original = stream.use { BitmapFactory.decodeStream(it) } ?: return null
    val maxDim = 1024
    val scale = minOf(maxDim.toFloat() / original.width, maxDim.toFloat() / original.height, 1f)
    val scaled = if (scale < 1f) {
        Bitmap.createScaledBitmap(
            original,
            (original.width * scale).toInt().coerceAtLeast(1),
            (original.height * scale).toInt().coerceAtLeast(1),
            true
        )
    } else {
        original
    }
    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
    if (scaled !== original) scaled.recycle()
    original.recycle()
    InlineImagePayload(
        mimeType = "image/jpeg",
        dataBase64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    )
}.getOrNull()

private fun formatReadableSize(bytes: Long): String {
    if (bytes <= 0L) return "size unknown"
    if (bytes < 1024L) return "$bytes B"
    if (bytes < 1024L * 1024L) return "${bytes / 1024L} KB"
    return String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}
