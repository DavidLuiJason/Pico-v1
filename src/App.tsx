import { useEffect, useRef, useState } from 'react';
import { Menu, Volume2, VolumeX } from 'lucide-react';
import { NavigationDrawer } from './components/NavigationDrawer';
import { ConversationView } from './components/ConversationView';
import { HistoryView } from './components/HistoryView';
import { FilesMediaView } from './components/FilesMediaView';
import { SettingsView } from './components/SettingsView';
import { HelpView } from './components/HelpView';
import { DeveloperSettingsView } from './components/DeveloperSettingsView';
import { PicoMark } from './components/PicoMark';
import { runOfflineIntelligence } from './pico/offlineEngine';
import {
  deleteLearningByCategories,
  recordObservation,
  setLearningApproval,
} from './pico/learningEngine';
import { redactSensitiveText } from './pico/security';
import { buildRedactedBackup, type PicoBackupBundle } from './pico/backup';
import {
  advanceQueue,
  createIdleQueue,
  pauseQueue,
  resumeQueue,
  startQueue,
  stopQueue,
  type SentenceQueueState,
  type VoiceUiState,
} from './pico/voicePlayback';
import {
  classifyAttachment,
  describeBinaryDocumentGap,
  isPlainTextFile,
  MAX_INLINE_IMAGE_BYTES,
  MAX_TEXT_EXTRACT_CHARS,
  summarizeCsvContent,
} from './pico/documentParser';
import {
  createNewConversation,
  loadAudit,
  loadConversations,
  loadLearning,
  loadMedia,
  loadNotes,
  loadPreferences,
  loadReminders,
  nextMediaAssetId,
  saveAudit,
  saveConversations,
  saveLearning,
  saveMedia,
  saveNotes,
  savePreferences,
  saveReminders,
} from './pico/storage';
import type {
  ActiveView,
  AuditEntry,
  ChatAttachment,
  ChatMessage,
  Conversation,
  LearningConcept,
  MediaAsset,
  NoteRecord,
  ReminderRecord,
  RiskLevel,
  UserPreferences,
} from './pico/types';

interface SpeechRecognitionAlternativeLike {
  transcript: string;
}

interface SpeechRecognitionResultLike {
  0: SpeechRecognitionAlternativeLike;
}

interface SpeechRecognitionEventLike {
  results: ArrayLike<SpeechRecognitionResultLike>;
}

interface SpeechRecognitionLike {
  lang: string;
  interimResults: boolean;
  maxAlternatives: number;
  start: () => void;
  stop: () => void;
  onresult: ((ev: SpeechRecognitionEventLike) => void) | null;
  onerror: (() => void) | null;
  onend: (() => void) | null;
}

export default function App() {
  const [conversations, setConversations] = useState<Conversation[]>(() => {
    const saved = loadConversations();
    return saved.length > 0 ? saved : [createNewConversation()];
  });
  const [activeConvId, setActiveConvId] = useState<string>(() => conversations[0].id);
  const [notes, setNotes] = useState<NoteRecord[]>(() => loadNotes());
  const [reminders, setReminders] = useState<ReminderRecord[]>(() => loadReminders());
  const [media, setMedia] = useState<MediaAsset[]>(() => loadMedia());
  const [concepts, setConcepts] = useState<LearningConcept[]>(() => loadLearning());
  const [auditLog, setAuditLog] = useState<AuditEntry[]>(() => loadAudit());
  const [prefs, setPrefs] = useState<UserPreferences>(() => loadPreferences());

  const [activeView, setActiveView] = useState<ActiveView>('chat');
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [input, setInput] = useState('');
  const [isProcessing, setIsProcessing] = useState(false);
  const [isOffline, setIsOffline] = useState<boolean>(() => !navigator.onLine);
  const [isListening, setIsListening] = useState(false);
  const [isSpeaking, setIsSpeaking] = useState(false);
  const [isPaused, setIsPaused] = useState(false);
  const [voiceState, setVoiceState] = useState<VoiceUiState>('ready');
  const [sentencePosition, setSentencePosition] = useState<{ index: number; total: number }>({ index: 0, total: 0 });
  const [speechNotice, setSpeechNotice] = useState<string | null>(null);
  const [pendingAttachments, setPendingAttachments] = useState<ChatAttachment[]>([]);

  const recognitionRef = useRef<SpeechRecognitionLike | null>(null);
  const abortControllerRef = useRef<AbortController | null>(null);
  const speechQueueRef = useRef<SentenceQueueState>(createIdleQueue(0));
  const speechSessionRef = useRef(0);
  const conversationsRef = useRef<Conversation[]>(conversations);
  conversationsRef.current = conversations;

  // Debounce conversation persistence so SSE streaming chunks never block the UI thread
  useEffect(() => {
    const id = window.setTimeout(() => saveConversations(conversations), 350);
    return () => window.clearTimeout(id);
  }, [conversations]);

  useEffect(() => {
    const flush = () => saveConversations(conversationsRef.current);
    window.addEventListener('beforeunload', flush);
    return () => window.removeEventListener('beforeunload', flush);
  }, []);

  useEffect(() => saveNotes(notes), [notes]);
  useEffect(() => saveReminders(reminders), [reminders]);
  useEffect(() => saveMedia(media), [media]);
  useEffect(() => saveLearning(concepts), [concepts]);
  useEffect(() => saveAudit(auditLog), [auditLog]);
  useEffect(() => savePreferences(prefs), [prefs]);

  useEffect(() => {
    const handleOnline = () => setIsOffline(false);
    const handleOffline = () => setIsOffline(true);
    window.addEventListener('online', handleOnline);
    window.addEventListener('offline', handleOffline);
    return () => {
      window.removeEventListener('online', handleOnline);
      window.removeEventListener('offline', handleOffline);
    };
  }, []);

  const activeConversation =
    conversations.find((c) => c.id === activeConvId) ?? conversations[0];

  function addAudit(category: string, riskLevel: RiskLevel, summary: string, outcome: string) {
    const { sanitized } = redactSensitiveText(summary);
    setAuditLog((prev) => [
      {
        id: `aud_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
        timestamp: Date.now(),
        category,
        riskLevel,
        summary: sanitized.slice(0, 180),
        outcome,
      },
      ...prev.slice(0, 199),
    ]);
  }

  function speakQueueCurrentSentence(sessionId: number) {
    if (typeof window === 'undefined' || !('speechSynthesis' in window)) {
      setSpeechNotice('Voice playback is not supported in this browser.');
      setVoiceState('error');
      return;
    }
    const q = speechQueueRef.current;
    if (q.sessionId !== sessionId || q.status !== 'speaking') return;
    const sentence = q.sentences[q.currentIndex];
    if (!sentence) {
      speechQueueRef.current = createIdleQueue(sessionId);
      setIsSpeaking(false);
      setIsPaused(false);
      setSentencePosition({ index: 0, total: 0 });
      setVoiceState('ready');
      return;
    }

    setSentencePosition({ index: q.currentIndex, total: q.sentences.length });
    const utterance = new SpeechSynthesisUtterance(sentence);
    utterance.rate = prefs.speechRate;
    utterance.onstart = () => {
      if (speechQueueRef.current.sessionId !== sessionId || speechQueueRef.current.status === 'paused') return;
      setIsSpeaking(true);
      setIsPaused(false);
      setVoiceState('speaking');
    };
    utterance.onend = () => {
      const current = speechQueueRef.current;
      if (current.sessionId !== sessionId || current.status !== 'speaking') return;
      const next = advanceQueue(current, sessionId);
      speechQueueRef.current = next;
      if (next.status === 'speaking') {
        speakQueueCurrentSentence(sessionId);
      } else {
        setIsSpeaking(false);
        setIsPaused(false);
        setSentencePosition({ index: 0, total: 0 });
        setVoiceState('ready');
      }
    };
    utterance.onerror = () => {
      if (speechQueueRef.current.sessionId !== sessionId || speechQueueRef.current.status === 'paused') return;
      setIsSpeaking(false);
      setIsPaused(false);
      setVoiceState('error');
    };
    window.speechSynthesis.speak(utterance);
  }

  function speakText(text: string, queue = false) {
    if (typeof window === 'undefined' || !('speechSynthesis' in window)) {
      setSpeechNotice('Voice playback is not supported in this browser.');
      setVoiceState('error');
      return;
    }
    if (queue && speechQueueRef.current.status === 'speaking') {
      const trimmed = text.trim();
      if (!trimmed) return;
      const current = speechQueueRef.current;
      const updated: SentenceQueueState = {
        ...current,
        sentences: [...current.sentences, trimmed],
      };
      speechQueueRef.current = updated;
      setSentencePosition({ index: updated.currentIndex, total: updated.sentences.length });
      return;
    }
    const nextSession = ++speechSessionRef.current;
    speechQueueRef.current = startQueue(nextSession, text);
    if (speechQueueRef.current.status !== 'speaking') return;
    window.speechSynthesis.cancel();
    setIsSpeaking(true);
    setIsPaused(false);
    setVoiceState('speaking');
    speakQueueCurrentSentence(nextSession);
  }

  function cancelActiveRequest() {
    abortControllerRef.current?.abort();
    abortControllerRef.current = null;
    setIsProcessing(false);
    stopSpeaking();
  }

  function stopSpeaking() {
    const nextSession = ++speechSessionRef.current;
    speechQueueRef.current = stopQueue(nextSession);
    if (typeof window !== 'undefined' && 'speechSynthesis' in window) {
      window.speechSynthesis.cancel();
    }
    setIsSpeaking(false);
    setIsPaused(false);
    setSentencePosition({ index: 0, total: 0 });
    setVoiceState(isListening ? 'listening' : 'ready');
  }

  function pauseSpeaking() {
    const current = speechQueueRef.current;
    if (current.status !== 'speaking') return;
    speechQueueRef.current = pauseQueue(current);
    if (typeof window !== 'undefined' && 'speechSynthesis' in window) {
      window.speechSynthesis.cancel();
    }
    setIsSpeaking(false);
    setIsPaused(true);
    setVoiceState('paused');
    setSentencePosition({ index: current.currentIndex, total: current.sentences.length });
  }

  function resumeSpeaking() {
    const current = speechQueueRef.current;
    if (current.status !== 'paused') return;
    const resumed = resumeQueue(current);
    speechQueueRef.current = resumed;
    if (resumed.status === 'speaking') {
      setIsSpeaking(true);
      setIsPaused(false);
      setVoiceState('speaking');
      speakQueueCurrentSentence(resumed.sessionId);
    } else {
      setIsSpeaking(false);
      setIsPaused(false);
      setSentencePosition({ index: 0, total: 0 });
      setVoiceState('ready');
    }
  }

  function toggleMic() {
    setSpeechNotice(null);
    if (isListening) {
      recognitionRef.current?.stop();
      setIsListening(false);
      setVoiceState('ready');
      return;
    }

    if (isSpeaking || isPaused) {
      stopSpeaking();
    }

    const w = window as unknown as {
      SpeechRecognition?: new () => SpeechRecognitionLike;
      webkitSpeechRecognition?: new () => SpeechRecognitionLike;
    };
    const SpeechRec = w.SpeechRecognition || w.webkitSpeechRecognition;
    if (!SpeechRec) {
      setSpeechNotice('Browser voice input is not available here. For genuine offline STT, use the native Android app (API 31+ on-device recognizer).');
      setVoiceState('error');
      return;
    }

    if (isOffline) {
      setSpeechNotice('Note: browser speech recognition may require an internet connection depending on your browser. True on-device offline STT runs in the native Android app.');
    }

    try {
      const rec = new SpeechRec();
      rec.lang = navigator.language || 'en-US';
      rec.interimResults = false;
      rec.maxAlternatives = 1;
      rec.onresult = (ev) => {
        const transcript = ev.results[0]?.[0]?.transcript?.trim();
        if (transcript) {
          // Place recognized text into the editable input so user can review/correct before sending.
          setInput((prev) => (prev.trim() ? `${prev.trim()} ${transcript}` : transcript));
          setSpeechNotice('Review or edit the recognized text below, then press Send.');
          setVoiceState('ready');
        }
      };
      rec.onerror = () => {
        setSpeechNotice('Could not capture voice audio. Check microphone permission or type below.');
        setIsListening(false);
        setVoiceState('permission_required');
      };
      rec.onend = () => {
        setIsListening(false);
        setVoiceState((prev) => (prev === 'listening' ? 'ready' : prev));
      };
      recognitionRef.current = rec;
      setIsListening(true);
      setVoiceState('listening');
      rec.start();
    } catch {
      setSpeechNotice('Microphone could not be started in this browser.');
      setIsListening(false);
      setVoiceState('error');
    }
  }

  function updateConversation(convId: string, updater: (c: Conversation) => Conversation) {
    setConversations((prev) => prev.map((c) => (c.id === convId ? updater(c) : c)));
  }

  function handleNewConversation() {
    const next = createNewConversation();
    setConversations((prev) => [next, ...prev]);
    setActiveConvId(next.id);
    setActiveView('chat');
  }

  async function handleAttachFiles(fileList: FileList | File[]) {
    const files = Array.from(fileList);
    if (files.length === 0) return;

    const added: ChatAttachment[] = [];
    for (const file of files.slice(0, 6)) {
      const assetId = nextMediaAssetId();
      const category = classifyAttachment(file);

      let previewDataUrl: string | undefined;
      let extractedText: string | undefined;
      let summaryNote = '';

      if (category === 'image') {
        if (file.size <= MAX_INLINE_IMAGE_BYTES) {
          previewDataUrl = await new Promise<string | undefined>((resolve) => {
            const reader = new FileReader();
            reader.onload = () => resolve(typeof reader.result === 'string' ? reader.result : undefined);
            reader.onerror = () => resolve(undefined);
            reader.readAsDataURL(file);
          });
          summaryNote = 'Image ready for inspection';
        } else {
          summaryNote = 'Image exceeds 4 MB inline limit; stored in library metadata only.';
        }
      } else if (isPlainTextFile(file)) {
        const text = await file.text().catch(() => '');
        extractedText = text.slice(0, MAX_TEXT_EXTRACT_CHARS);
        summaryNote = /\.csv$/i.test(file.name)
          ? summarizeCsvContent(text)
          : `Parsed ${Math.max(1, text.split('\n').length)} line(s) locally`;
      } else if (category === 'document') {
        summaryNote = describeBinaryDocumentGap(file.name);
      } else if (category === 'video') {
        summaryNote = 'Video attached (frame/metadata analysis runs natively on Android).';
      } else if (category === 'audio') {
        summaryNote = 'Audio attached (offline transcription requires an installed local STT engine on Android).';
      } else if (category === 'archive') {
        summaryNote = 'Archive attached safely without auto-extracting.';
      } else {
        summaryNote = 'File attached.';
      }

      const attachment: ChatAttachment = {
        assetId,
        name: file.name,
        category,
        mimeType: file.type || 'application/octet-stream',
        sizeBytes: file.size,
        previewDataUrl,
        extractedText,
        summaryNote,
      };
      added.push(attachment);

      // Register in the central local file & media library with the same stable asset ID
      setMedia((prev) => [
        {
          assetId,
          name: file.name,
          mediaType:
            category === 'image'
              ? 'image'
              : category === 'video'
                ? 'video'
                : category === 'document'
                  ? 'text'
                  : 'other',
          mimeType: attachment.mimeType,
          sizeBytes: file.size,
          description: summaryNote || file.name,
          tags: [category],
          textContent: extractedText,
          previewDataUrl: category === 'image' ? previewDataUrl : undefined,
          conversationId: activeConversation.id,
          createdAt: Date.now(),
        },
        ...prev,
      ]);
    }

    setPendingAttachments((prev) => [...prev, ...added].slice(0, 6));
  }

  function handleRemoveAttachment(assetId: string) {
    setPendingAttachments((prev) => prev.filter((a) => a.assetId !== assetId));
  }

  async function handleSend(overrideText?: string) {
    const attachmentsToSend = overrideText ? [] : pendingAttachments;
    const raw = (overrideText ?? input).trim();
    if ((!raw && attachmentsToSend.length === 0) || isProcessing) return;

    const effectiveRaw = raw || `Please inspect the attached ${attachmentsToSend.map((a) => a.category).join(', ')}.`;
    if (!overrideText) {
      setInput('');
      setPendingAttachments([]);
    }
    setSpeechNotice(null);
    setActiveView('chat');

    const { sanitized, redactedCount } = redactSensitiveText(effectiveRaw);
    if (redactedCount > 0) {
      addAudit('privacy', 'high', `Redacted ${redactedCount} sensitive item(s) from message`, 'redacted');
    }

    const userMsg: ChatMessage = {
      id: `msg_u_${Date.now()}`,
      role: 'user',
      content: sanitized,
      source: 'local',
      createdAt: Date.now(),
      attachments: attachmentsToSend.length > 0 ? attachmentsToSend : undefined,
    };

    const convId = activeConversation.id;
    updateConversation(convId, (c) => ({
      ...c,
      title: c.title === 'New conversation' ? sanitized.slice(0, 44) : c.title,
      updatedAt: Date.now(),
      messages: [...c.messages, userMsg],
    }));

    setIsProcessing(true);
    try {
      // 1. Local-first offline intelligence engine (bypass when user attaches media for inspection)
      const localResult =
        attachmentsToSend.length === 0
          ? runOfflineIntelligence(effectiveRaw, {
              notes,
              reminders,
              media,
              concepts,
            })
          : { handled: false as const };

      if (localResult.handled && localResult.reply) {
        if (localResult.newNote) {
          setNotes((prev) => [
            { id: `note_${Date.now()}`, text: localResult.newNote!, createdAt: Date.now() },
            ...prev,
          ]);
        }
        if (localResult.newReminder) {
          setReminders((prev) => [
            {
              id: `rem_${Date.now()}`,
              text: localResult.newReminder!.text,
              whenLabel: localResult.newReminder!.whenLabel,
              done: false,
              createdAt: Date.now(),
            },
            ...prev,
          ]);
        }

        const assistantMsg: ChatMessage = {
          id: `msg_a_${Date.now()}`,
          role: 'assistant',
          content: localResult.reply,
          source: localResult.source ?? 'local',
          createdAt: Date.now(),
          pendingAction: localResult.pendingAction,
          actionState: localResult.pendingAction ? 'pending' : undefined,
          telHref: localResult.telHref,
        };

        updateConversation(convId, (c) => ({
          ...c,
          updatedAt: Date.now(),
          messages: [...c.messages, assistantMsg],
        }));

        if (localResult.intentId === 'critical_blocked') {
          addAudit('security', 'critical', 'Blocked banking/credential automation request', 'blocked');
        } else if (localResult.pendingAction) {
          addAudit('action', localResult.pendingAction.riskLevel, localResult.pendingAction.userFacingSummary, 'awaiting_confirmation');
        } else if (localResult.intentId && prefs.saveLearning) {
          setConcepts((prev) => recordObservation(prev, raw, localResult.intentId!, 'low'));
          addAudit('local', 'low', `Handled locally (${localResult.intentId})`, 'success');
        }

        if (prefs.voiceEnabled) speakText(localResult.reply);
        if (localResult.openView) setActiveView(localResult.openView);
        return;
      }

      // 2. Offline check before attempting external AI
      if (isOffline) {
        const offlineMsg =
          'You are offline right now. I can still calculate, convert units, tell the time, save notes, add reminders, and read your saved text aloud.';
        updateConversation(convId, (c) => ({
          ...c,
          updatedAt: Date.now(),
          messages: [
            ...c.messages,
            { id: `msg_off_${Date.now()}`, role: 'assistant', content: offlineMsg, source: 'local', createdAt: Date.now() },
          ],
        }));
        if (prefs.voiceEnabled) speakText(offlineMsg);
        return;
      }

      // 3. Server-side Gemini free-tier SSE streaming call (supports inline images + locally extracted doc text)
      const streamMsgId = `msg_g_${Date.now()}`;
      updateConversation(convId, (c) => ({
        ...c,
        updatedAt: Date.now(),
        messages: [
          ...c.messages,
          { id: streamMsgId, role: 'assistant', content: '', source: 'gemini', createdAt: Date.now() },
        ],
      }));

      const recentTurns = activeConversation.messages.slice(-4).map((m) => ({
        role: m.role,
        content: m.content,
      }));

      const inlineImages = attachmentsToSend
        .filter((a) => a.category === 'image' && a.previewDataUrl)
        .slice(0, 3)
        .map((a) => ({ mimeType: a.mimeType, base64Data: a.previewDataUrl }));

      const docContext = attachmentsToSend
        .filter((a) => a.extractedText && a.extractedText.trim().length > 0)
        .map((a) => `[${a.name}]\n${a.extractedText}`)
        .join('\n\n')
        .slice(0, 12_000);

      abortControllerRef.current?.abort();
      const controller = new AbortController();
      abortControllerRef.current = controller;
      const clientTimeout = window.setTimeout(() => controller.abort(), 26_000);

      let res: Response;
      try {
        res = await fetch('/api/pico/chat', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          signal: controller.signal,
          body: JSON.stringify({
            message: sanitized,
            summary: activeConversation.summary,
            recentTurns,
            images: inlineImages.length > 0 ? inlineImages : undefined,
            documentContext: docContext || undefined,
            stream: true,
          }),
        });
      } finally {
        window.clearTimeout(clientTimeout);
      }

      if (!res.ok || !res.body) {
        let errorMsg = 'Unable to reach the online assistant right now.';
        try {
          const errJson = await res.json();
          if (errJson?.error) errorMsg = errJson.error;
        } catch {
          // keep default message
        }
        updateConversation(convId, (c) => ({
          ...c,
          messages: c.messages.map((m) => (m.id === streamMsgId ? { ...m, content: errorMsg } : m)),
        }));
        addAudit('online_ai', 'low', 'Online assistant request failed', `http_${res.status}`);
        return;
      }

      if (prefs.voiceEnabled) stopSpeaking();
      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = '';
      let accumulated = '';
      let spokenOffset = 0;
      let streamError: string | null = null;

      const flushCompleteSentences = (flushAll = false) => {
        if (!prefs.voiceEnabled) return;
        const remainder = accumulated.slice(spokenOffset);
        if (!remainder.trim()) return;
        if (flushAll) {
          speakText(remainder.trim(), true);
          spokenOffset = accumulated.length;
          return;
        }
        const sentenceEnd = remainder.match(/^([\s\S]*?[.!?])(?:\s+|$)/);
        if (sentenceEnd && sentenceEnd[1].trim().length >= 8) {
          speakText(sentenceEnd[1].trim(), true);
          spokenOffset += sentenceEnd[0].length;
        }
      };

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const parts = buffer.split('\n\n');
        buffer = parts.pop() ?? '';

        for (const chunk of parts) {
          const eventMatch = chunk.match(/^event:\s*(.+)$/m);
          const dataMatch = chunk.match(/^data:\s*(.+)$/m);
          if (!eventMatch || !dataMatch) continue;
          const evType = eventMatch[1].trim();
          const payload = JSON.parse(dataMatch[1]);
          if (evType === 'delta' && typeof payload.text === 'string') {
            accumulated += payload.text;
            updateConversation(convId, (c) => ({
              ...c,
              messages: c.messages.map((m) =>
                m.id === streamMsgId ? { ...m, content: accumulated } : m
              ),
            }));
            flushCompleteSentences(false);
          } else if (evType === 'sources' && Array.isArray(payload.sources)) {
            updateConversation(convId, (c) => ({
              ...c,
              messages: c.messages.map((m) =>
                m.id === streamMsgId ? { ...m, sources: payload.sources } : m
              ),
            }));
          } else if (evType === 'error' && typeof payload.error === 'string') {
            streamError = payload.error;
          }
        }
      }

      if (streamError) {
        updateConversation(convId, (c) => ({
          ...c,
          messages: c.messages.map((m) =>
            m.id === streamMsgId ? { ...m, content: accumulated || streamError! } : m
          ),
        }));
        addAudit('online_ai', 'low', 'Stream interrupted with error', 'error');
      } else {
        flushCompleteSentences(true);
      }
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') {
        addAudit('online_ai', 'low', 'Online request cancelled or timed out', 'cancelled');
        return;
      }
      const msg = err instanceof Error ? err.message : 'Something went wrong while contacting PICO online.';
      updateConversation(convId, (c) => ({
        ...c,
        updatedAt: Date.now(),
        messages: [
          ...c.messages,
          { id: `msg_err_${Date.now()}`, role: 'assistant', content: msg, source: 'local', createdAt: Date.now() },
        ],
      }));
    } finally {
      abortControllerRef.current = null;
      setIsProcessing(false);
    }
  }

  function handleConfirmAction(messageId: string, approved: boolean) {
    updateConversation(activeConversation.id, (c) => ({
      ...c,
      messages: c.messages.map((m) =>
        m.id === messageId ? { ...m, actionState: approved ? 'confirmed' : 'cancelled' } : m
      ),
    }));
    addAudit('confirmation', 'elevated', approved ? 'User confirmed proposed action' : 'User cancelled proposed action', approved ? 'confirmed' : 'cancelled');
  }

  function handleAddFile(file: File) {
    const assetId = nextMediaAssetId();
    const isImage = file.type.startsWith('image/');
    const isText = file.type.startsWith('text/') || /\.(txt|md)$/i.test(file.name);

    if (isText) {
      const reader = new FileReader();
      reader.onload = () => {
        const content = typeof reader.result === 'string' ? reader.result : '';
        const asset: MediaAsset = {
          assetId,
          name: file.name,
          mediaType: 'text',
          mimeType: file.type || 'text/plain',
          sizeBytes: file.size,
          description: file.name,
          tags: ['document'],
          textContent: content,
          conversationId: activeConversation.id,
          createdAt: Date.now(),
        };
        setMedia((prev) => [asset, ...prev]);
      };
      reader.readAsText(file);
      return;
    }

    if (isImage) {
      const reader = new FileReader();
      reader.onload = () => {
        const dataUrl = typeof reader.result === 'string' ? reader.result : undefined;
        const asset: MediaAsset = {
          assetId,
          name: file.name,
          mediaType: 'image',
          mimeType: file.type,
          sizeBytes: file.size,
          description: file.name,
          tags: ['image'],
          previewDataUrl: dataUrl,
          conversationId: activeConversation.id,
          createdAt: Date.now(),
        };
        setMedia((prev) => [asset, ...prev]);
      };
      reader.readAsDataURL(file);
      return;
    }

    setMedia((prev) => [
      {
        assetId,
        name: file.name,
        mediaType: 'other',
        mimeType: file.type || 'application/octet-stream',
        sizeBytes: file.size,
        description: file.name,
        tags: [],
        conversationId: activeConversation.id,
        createdAt: Date.now(),
      },
      ...prev,
    ]);
  }

  function handleAddPastedDocument(title: string, text: string) {
    const assetId = nextMediaAssetId();
    setMedia((prev) => [
      {
        assetId,
        name: title,
        mediaType: 'text',
        mimeType: 'text/plain',
        sizeBytes: new Blob([text]).size,
        description: title,
        tags: ['reader'],
        textContent: text,
        conversationId: activeConversation.id,
        createdAt: Date.now(),
      },
      ...prev,
    ]);
  }

  return (
    <div className="flex h-screen flex-col bg-pico-canvas text-pico-ink">
      {/* Minimal accessible top bar: menu, wordmark, voice toggle */}
      <header className="sticky top-0 z-30 flex h-14 shrink-0 items-center justify-between gap-4 border-b border-pico-border bg-pico-surface px-3 sm:px-5">
        <button
          type="button"
          onClick={() => setDrawerOpen(true)}
          aria-label="Open navigation menu"
          className="flex h-11 w-11 items-center justify-center rounded-xl text-pico-ink hover:bg-pico-subtle transition-colors"
        >
          <Menu className="h-5 w-5" />
        </button>

        <button
          type="button"
          onClick={() => setActiveView('chat')}
          className="flex items-center gap-2.5 whitespace-nowrap shrink-0"
        >
          <PicoMark size={26} />
          <span className="font-display text-lg font-semibold tracking-tight text-pico-ink">
            PICO
          </span>
        </button>

        <button
          type="button"
          onClick={() => {
            if (prefs.voiceEnabled) stopSpeaking();
            setPrefs((prev) => ({ ...prev, voiceEnabled: !prev.voiceEnabled }));
          }}
          aria-label={prefs.voiceEnabled ? 'Mute spoken replies' : 'Enable spoken replies'}
          className="flex h-11 w-11 items-center justify-center rounded-xl text-pico-ink hover:bg-pico-subtle transition-colors"
        >
          {prefs.voiceEnabled ? <Volume2 className="h-5 w-5" /> : <VolumeX className="h-5 w-5 text-pico-muted" />}
        </button>
      </header>

      <NavigationDrawer
        open={drawerOpen}
        activeView={activeView}
        onClose={() => setDrawerOpen(false)}
        onNewConversation={handleNewConversation}
        onSelectView={setActiveView}
        onOpenDeveloperSettings={() => {
          setActiveView('developer');
          setDrawerOpen(false);
        }}
      />

      <main className="flex flex-1 flex-col overflow-hidden">
        {activeView === 'chat' && (
          <ConversationView
            messages={activeConversation.messages}
            input={input}
            onInputChange={setInput}
            onSend={(text) => void handleSend(text)}
            pendingAttachments={pendingAttachments}
            onAttachFiles={(files) => void handleAttachFiles(files)}
            onRemoveAttachment={handleRemoveAttachment}
            isProcessing={isProcessing}
            isListening={isListening}
            isSpeaking={isSpeaking}
            isPaused={isPaused}
            voiceState={voiceState}
            sentencePosition={sentencePosition}
            onToggleMic={toggleMic}
            onSpeakMessage={speakText}
            onPauseSpeaking={pauseSpeaking}
            onResumeSpeaking={resumeSpeaking}
            onStopSpeaking={stopSpeaking}
            onCancelRequest={cancelActiveRequest}
            onConfirmAction={handleConfirmAction}
            speechNotice={speechNotice}
            isOffline={isOffline}
            fontSize={prefs.fontSize}
          />
        )}

        {activeView === 'history' && (
          <HistoryView
            conversations={conversations}
            activeId={activeConversation.id}
            onSelect={(id) => {
              setActiveConvId(id);
              setActiveView('chat');
            }}
            onRename={(id, title) =>
              updateConversation(id, (c) => ({ ...c, title, updatedAt: Date.now() }))
            }
            onDelete={(id) => {
              setConversations((prev) => {
                const remaining = prev.filter((c) => c.id !== id);
                if (remaining.length === 0) {
                  const fresh = createNewConversation();
                  setActiveConvId(fresh.id);
                  return [fresh];
                }
                if (activeConvId === id) setActiveConvId(remaining[0].id);
                return remaining;
              });
              addAudit('memory', 'high', 'Deleted a saved conversation', 'deleted');
            }}
            onNew={handleNewConversation}
          />
        )}

        {activeView === 'files' && (
          <FilesMediaView
            media={media}
            notes={notes}
            reminders={reminders}
            onAddFile={handleAddFile}
            onAddPastedDocument={handleAddPastedDocument}
            onDeleteMedia={(assetId) => {
              setMedia((prev) => prev.filter((m) => m.assetId !== assetId));
              addAudit('memory', 'high', `Deleted media asset ${assetId}`, 'deleted');
            }}
            onAddNote={(text) =>
              setNotes((prev) => [{ id: `note_${Date.now()}`, text, createdAt: Date.now() }, ...prev])
            }
            onDeleteNote={(id) => setNotes((prev) => prev.filter((n) => n.id !== id))}
            onToggleReminder={(id) =>
              setReminders((prev) => prev.map((r) => (r.id === id ? { ...r, done: !r.done } : r)))
            }
            onDeleteReminder={(id) => setReminders((prev) => prev.filter((r) => r.id !== id))}
            onSpeakSection={speakText}
            onPauseSpeaking={pauseSpeaking}
            onResumeSpeaking={resumeSpeaking}
            onStopSpeaking={stopSpeaking}
            isSpeaking={isSpeaking}
            isPaused={isPaused}
          />
        )}

        {activeView === 'settings' && (
          <SettingsView
            prefs={prefs}
            onUpdatePrefs={setPrefs}
            concepts={concepts}
            onDeleteConcept={(id) => setConcepts((prev) => prev.filter((c) => c.id !== id))}
            onClearLearning={() => setConcepts([])}
            auditLog={auditLog}
            onClearAudit={() => setAuditLog([])}
            onExportBackup={() => {
              const bundle = buildRedactedBackup({
                conversations,
                notes,
                reminders,
                media,
                learning: concepts,
                preferences: prefs,
              });
              const blob = new Blob([JSON.stringify(bundle, null, 2)], { type: 'application/json' });
              const url = URL.createObjectURL(blob);
              const a = document.createElement('a');
              a.href = url;
              a.download = `pico-backup-${new Date().toISOString().slice(0, 10)}.json`;
              a.click();
              URL.revokeObjectURL(url);
              addAudit('backup', 'normal', 'Exported redacted local backup', 'completed');
            }}
            onImportBackup={(bundle: PicoBackupBundle) => {
              if (bundle.conversations.length > 0) {
                setConversations(bundle.conversations);
                setActiveConvId(bundle.conversations[0].id);
              }
              setNotes(bundle.notes);
              setReminders(bundle.reminders);
              setMedia(bundle.media);
              setConcepts(bundle.learning);
              setPrefs(bundle.preferences);
              addAudit('backup', 'high', `Imported backup (${bundle.conversations.length} conversations)`, 'completed');
            }}
            onResetAllData={() => {
              const fresh = createNewConversation();
              setConversations([fresh]);
              setActiveConvId(fresh.id);
              setNotes([]);
              setReminders([]);
              setMedia([]);
              setConcepts([]);
              setAuditLog([]);
            }}
          />
        )}

        {activeView === 'help' && (
          <HelpView
            onTryPrompt={(prompt) => {
              setActiveView('chat');
              void handleSend(prompt);
            }}
          />
        )}

        {activeView === 'developer' && (
          <DeveloperSettingsView
            prefs={prefs}
            onUpdatePrefs={setPrefs}
            concepts={concepts}
            onAddLearningRecord={(record) => {
              setConcepts((prev) => [record, ...prev].slice(0, 200));
              addAudit('learning', record.riskLevel, `Added proposed ${record.category ?? 'learning'} entry`, 'proposed');
            }}
            onImportLearningRecords={(imported) => {
              setConcepts((prev) => [...imported, ...prev].slice(0, 200));
              addAudit('learning', 'normal', `Imported ${imported.length} learning entry(ies) for review`, 'proposed');
            }}
            onSetLearningStatus={(id, status) => {
              setConcepts((prev) => setLearningApproval(prev, id, status));
              addAudit('learning', 'low', `Updated learning record status to ${status}`, status);
            }}
            onDeleteLearningRecord={(id) => {
              setConcepts((prev) => prev.filter((c) => c.id !== id));
              addAudit('learning', 'normal', 'Deleted a learning record', 'deleted');
            }}
            onClearLearningCategories={(categories) => {
              setConcepts((prev) => deleteLearningByCategories(prev, categories));
              addAudit('learning', 'high', `Cleared learning categories: ${categories.join(', ')}`, 'deleted');
            }}
            onClearAllLearning={() => {
              setConcepts([]);
              addAudit('learning', 'high', 'Cleared all local learning records', 'deleted');
            }}
            onBack={() => setActiveView('chat')}
          />
        )}
      </main>
    </div>
  );
}
