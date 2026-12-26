import { useEffect, useRef, useState } from 'react';
import {
  ArrowUp,
  Camera,
  Check,
  FileText,
  Film,
  FolderOpen,
  Image as ImageIcon,
  Mic,
  MicOff,
  Music,
  Pause,
  Phone,
  Play,
  Plus,
  Square,
  Volume2,
  X,
} from 'lucide-react';
import { formatBytes } from '../pico/backup';
import type { ChatAttachment, ChatMessage, UserPreferences } from '../pico/types';
import type { VoiceUiState } from '../pico/voicePlayback';

interface ConversationViewProps {
  messages: ChatMessage[];
  input: string;
  onInputChange: (val: string) => void;
  onSend: (text?: string) => void;
  pendingAttachments: ChatAttachment[];
  onAttachFiles: (files: FileList | File[]) => void;
  onRemoveAttachment: (assetId: string) => void;
  isProcessing: boolean;
  isListening: boolean;
  isSpeaking: boolean;
  isPaused: boolean;
  voiceState: VoiceUiState;
  sentencePosition: { index: number; total: number };
  onToggleMic: () => void;
  onSpeakMessage: (text: string) => void;
  onPauseSpeaking: () => void;
  onResumeSpeaking: () => void;
  onStopSpeaking: () => void;
  onCancelRequest: () => void;
  onConfirmAction: (messageId: string, approved: boolean) => void;
  speechNotice: string | null;
  isOffline: boolean;
  fontSize: UserPreferences['fontSize'];
}

const STARTER_REQUESTS = [
  'What is 145 * 8?',
  'Convert 5 miles to km',
  'What time is it?',
  'Take a note: buy milk and bread',
  'Find my downloaded documents',
  'Turn on my flashlight',
];

export function ConversationView({
  messages,
  input,
  onInputChange,
  onSend,
  pendingAttachments,
  onAttachFiles,
  onRemoveAttachment,
  isProcessing,
  isListening,
  isSpeaking,
  isPaused,
  voiceState,
  sentencePosition,
  onToggleMic,
  onSpeakMessage,
  onPauseSpeaking,
  onResumeSpeaking,
  onStopSpeaking,
  onCancelRequest,
  onConfirmAction,
  speechNotice,
  isOffline,
  fontSize,
}: ConversationViewProps) {
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const lastCountRef = useRef(messages.length);
  const [attachMenuOpen, setAttachMenuOpen] = useState(false);

  const cameraInputRef = useRef<HTMLInputElement | null>(null);
  const imageInputRef = useRef<HTMLInputElement | null>(null);
  const videoInputRef = useRef<HTMLInputElement | null>(null);
  const audioInputRef = useRef<HTMLInputElement | null>(null);
  const docInputRef = useRef<HTMLInputElement | null>(null);
  const anyFileInputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    const isNewMessage = messages.length !== lastCountRef.current;
    lastCountRef.current = messages.length;
    bottomRef.current?.scrollIntoView({
      behavior: isNewMessage ? 'smooth' : 'auto',
      block: 'end',
    });
  }, [messages.length, messages[messages.length - 1]?.content]);

  const proseClass =
    fontSize === 'xlarge'
      ? 'text-[19px] leading-[1.6]'
      : fontSize === 'large'
        ? 'text-[17px] leading-[1.58]'
        : 'text-[15px] leading-[1.55]';

  const showSuggestions = messages.length <= 1;
  const canSend = (input.trim().length > 0 || pendingAttachments.length > 0) && !isProcessing;

  function handlePicked(files: FileList | null) {
    if (files && files.length > 0) {
      onAttachFiles(files);
    }
    setAttachMenuOpen(false);
  }

  return (
    <div className="flex flex-1 flex-col overflow-hidden">
      <div className="flex-1 overflow-y-auto px-4 py-6 sm:px-6">
        <div className="mx-auto w-full max-w-3xl space-y-5">
          {messages.map((msg) => {
            const isUser = msg.role === 'user';
            return (
              <div
                key={msg.id}
                className={`flex ${isUser ? 'justify-end' : 'justify-start'}`}
              >
                <div
                  className={`max-w-[90%] sm:max-w-[78%] rounded-2xl px-5 py-3.5 ${
                    isUser
                      ? 'bg-pico-accent text-white'
                      : 'bg-pico-surface text-pico-ink border border-pico-border'
                  }`}
                >
                  {msg.attachments && msg.attachments.length > 0 && (
                    <div className="mb-3 space-y-2">
                      {msg.attachments.map((att) => (
                        <div
                          key={att.assetId}
                          className={`flex items-center gap-3 rounded-xl px-3 py-2 text-xs ${
                            isUser
                              ? 'bg-white/15 text-white'
                              : 'bg-pico-canvas text-pico-ink border border-pico-border'
                          }`}
                        >
                          {att.previewDataUrl && att.category === 'image' ? (
                            <img
                              src={att.previewDataUrl}
                              alt={att.name}
                              className="h-12 w-12 rounded-lg object-cover shrink-0"
                            />
                          ) : att.category === 'video' ? (
                            <Film className="h-4 w-4 shrink-0" />
                          ) : att.category === 'audio' ? (
                            <Music className="h-4 w-4 shrink-0" />
                          ) : (
                            <FileText className="h-4 w-4 shrink-0" />
                          )}
                          <div className="min-w-0 flex-1">
                            <p className="font-medium truncate">{att.name}</p>
                            <p className={isUser ? 'text-white/80' : 'text-pico-muted'}>
                              {att.category} · {formatBytes(att.sizeBytes)}
                              {att.summaryNote ? ` · ${att.summaryNote}` : ''}
                            </p>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}

                  <p className={`${proseClass} whitespace-pre-wrap break-words`}>
                    {msg.content || (isProcessing ? 'Thinking...' : '')}
                  </p>

                  {msg.pendingAction && msg.actionState === 'pending' && (
                    <div className="mt-4 flex flex-wrap items-center gap-2.5 border-t border-pico-border pt-3.5">
                      {msg.telHref ? (
                        <a
                          href={msg.telHref}
                          onClick={() => onConfirmAction(msg.id, true)}
                          className="inline-flex min-h-[44px] items-center gap-2 rounded-xl bg-pico-accent px-4 py-2 text-sm font-medium text-white hover:bg-pico-accent-hover transition-colors whitespace-nowrap"
                        >
                          <Phone className="h-4 w-4" />
                          Open dialer
                        </a>
                      ) : (
                        <button
                          type="button"
                          onClick={() => onConfirmAction(msg.id, true)}
                          className="inline-flex min-h-[44px] items-center gap-2 rounded-xl bg-pico-accent px-4 py-2 text-sm font-medium text-white hover:bg-pico-accent-hover transition-colors whitespace-nowrap"
                        >
                          <Check className="h-4 w-4" />
                          Confirm
                        </button>
                      )}
                      <button
                        type="button"
                        onClick={() => onConfirmAction(msg.id, false)}
                        className="inline-flex min-h-[44px] items-center gap-2 rounded-xl border border-pico-border bg-pico-surface px-4 py-2 text-sm font-medium text-pico-ink hover:bg-pico-subtle transition-colors whitespace-nowrap"
                      >
                        <X className="h-4 w-4" />
                        Cancel
                      </button>
                    </div>
                  )}

                  {msg.pendingAction && msg.actionState && msg.actionState !== 'pending' && (
                    <p className="mt-2.5 text-xs text-pico-muted">
                      {msg.actionState === 'confirmed' ? 'Confirmed by you.' : 'Cancelled.'}
                    </p>
                  )}

                  {!isUser && msg.sources && msg.sources.length > 0 && (
                    <div className="mt-3 border-t border-pico-border pt-2.5 text-xs text-pico-muted">
                      <p className="mb-1.5 font-medium text-pico-ink">Sources</p>
                      <ul className="space-y-1">
                        {msg.sources.map((src) => (
                          <li key={src.url}>
                            <a
                              href={src.url}
                              target="_blank"
                              rel="noopener noreferrer"
                              className="text-pico-accent underline underline-offset-2 hover:text-pico-accent-hover break-all"
                            >
                              {src.title || src.url}
                            </a>
                          </li>
                        ))}
                      </ul>
                    </div>
                  )}

                  {!isUser && msg.content && (
                    <div className="mt-2.5 flex items-center gap-3 text-xs text-pico-muted">
                      <button
                        type="button"
                        onClick={() => onSpeakMessage(msg.content)}
                        className="inline-flex min-h-[36px] items-center gap-1.5 rounded-lg px-2 py-1 text-pico-muted hover:bg-pico-subtle hover:text-pico-ink transition-colors whitespace-nowrap"
                        aria-label="Read this reply aloud"
                      >
                        <Volume2 className="h-3.5 w-3.5" />
                        Listen
                      </button>
                    </div>
                  )}
                </div>
              </div>
            );
          })}

          {showSuggestions && (
            <div className="pt-4">
              <p className="mb-3 text-sm text-pico-muted">Try asking</p>
              <div className="flex flex-wrap gap-2.5">
                {STARTER_REQUESTS.map((prompt) => (
                  <button
                    key={prompt}
                    type="button"
                    onClick={() => onSend(prompt)}
                    className="min-h-[44px] rounded-xl border border-pico-border bg-pico-surface px-4 py-2 text-left text-[15px] text-pico-ink hover:border-pico-accent hover:text-pico-accent transition-colors"
                  >
                    {prompt}
                  </button>
                ))}
              </div>
            </div>
          )}

          <div ref={bottomRef} />
        </div>
      </div>

      {/* Hidden pickers wired to the universal (+) attachment menu */}
      <input
        ref={cameraInputRef}
        type="file"
        accept="image/*"
        capture="environment"
        className="hidden"
        onChange={(e) => {
          handlePicked(e.target.files);
          e.target.value = '';
        }}
      />
      <input
        ref={imageInputRef}
        type="file"
        accept="image/*"
        multiple
        className="hidden"
        onChange={(e) => {
          handlePicked(e.target.files);
          e.target.value = '';
        }}
      />
      <input
        ref={videoInputRef}
        type="file"
        accept="video/*"
        multiple
        className="hidden"
        onChange={(e) => {
          handlePicked(e.target.files);
          e.target.value = '';
        }}
      />
      <input
        ref={audioInputRef}
        type="file"
        accept="audio/*"
        multiple
        className="hidden"
        onChange={(e) => {
          handlePicked(e.target.files);
          e.target.value = '';
        }}
      />
      <input
        ref={docInputRef}
        type="file"
        accept=".pdf,.txt,.md,.doc,.docx,.rtf,.odt,.xls,.xlsx,.csv,.ods,.ppt,.pptx,.odp,.xml,.json,.html,.htm"
        multiple
        className="hidden"
        onChange={(e) => {
          handlePicked(e.target.files);
          e.target.value = '';
        }}
      />
      <input
        ref={anyFileInputRef}
        type="file"
        multiple
        className="hidden"
        onChange={(e) => {
          handlePicked(e.target.files);
          e.target.value = '';
        }}
      />

      <div className="relative border-t border-pico-border bg-pico-surface px-4 py-3.5 sm:px-6">
        <div className="mx-auto w-full max-w-3xl">
          {(isListening || isProcessing || isSpeaking || isPaused || voiceState === 'permission_required' || speechNotice || isOffline) && (
            <div className="mb-2.5 flex flex-wrap items-center justify-between gap-3 text-sm text-pico-muted">
              <span>
                {isListening
                  ? 'Listening… speak when ready.'
                  : isProcessing
                    ? 'Working on your request…'
                    : isPaused
                      ? sentencePosition.total > 1
                        ? `Paused (${sentencePosition.index + 1}/${sentencePosition.total}).`
                        : 'Paused.'
                      : isSpeaking
                        ? sentencePosition.total > 1
                          ? `Speaking aloud (${sentencePosition.index + 1}/${sentencePosition.total}).`
                          : 'Speaking aloud.'
                        : speechNotice
                          ? speechNotice
                          : voiceState === 'permission_required'
                            ? 'Microphone permission is required for voice input.'
                            : 'Offline mode — local tools are still ready.'}
              </span>
              <div className="flex items-center gap-1.5 shrink-0">
                {isListening && (
                  <button
                    type="button"
                    onClick={onToggleMic}
                    className="inline-flex min-h-[36px] items-center gap-1.5 rounded-lg px-2.5 py-1 text-sm font-medium text-pico-muted hover:bg-pico-subtle hover:text-pico-ink transition-colors whitespace-nowrap"
                  >
                    <X className="h-3.5 w-3.5" />
                    Cancel
                  </button>
                )}
                {isProcessing && (
                  <button
                    type="button"
                    onClick={onCancelRequest}
                    className="inline-flex min-h-[36px] items-center gap-1.5 rounded-lg px-2.5 py-1 text-sm font-medium text-pico-muted hover:bg-pico-subtle hover:text-pico-ink transition-colors whitespace-nowrap"
                  >
                    <X className="h-3.5 w-3.5" />
                    Cancel
                  </button>
                )}
                {isSpeaking && !isPaused && (
                  <button
                    type="button"
                    onClick={onPauseSpeaking}
                    className="inline-flex min-h-[36px] items-center gap-1.5 rounded-lg px-2.5 py-1 text-sm font-medium text-pico-ink hover:bg-pico-subtle transition-colors whitespace-nowrap"
                  >
                    <Pause className="h-3.5 w-3.5" />
                    Pause
                  </button>
                )}
                {isPaused && (
                  <button
                    type="button"
                    onClick={onResumeSpeaking}
                    className="inline-flex min-h-[36px] items-center gap-1.5 rounded-lg px-2.5 py-1 text-sm font-medium text-pico-accent hover:bg-pico-accent-soft transition-colors whitespace-nowrap"
                  >
                    <Play className="h-3.5 w-3.5" />
                    Resume
                  </button>
                )}
                {(isSpeaking || isPaused) && (
                  <button
                    type="button"
                    onClick={onStopSpeaking}
                    className="inline-flex min-h-[36px] items-center gap-1.5 rounded-lg px-2.5 py-1 text-sm font-medium text-pico-accent hover:bg-pico-accent-soft transition-colors whitespace-nowrap"
                  >
                    <Square className="h-3.5 w-3.5 fill-current" />
                    Stop
                  </button>
                )}
              </div>
            </div>
          )}

          {/* Universal attachment previews before sending */}
          {pendingAttachments.length > 0 && (
            <div className="mb-2.5 flex flex-wrap gap-2">
              {pendingAttachments.map((att) => (
                <div
                  key={att.assetId}
                  className="flex items-center gap-2 rounded-xl border border-pico-border bg-pico-canvas px-2.5 py-1.5 text-xs text-pico-ink"
                >
                  {att.previewDataUrl && att.category === 'image' ? (
                    <img
                      src={att.previewDataUrl}
                      alt={att.name}
                      className="h-8 w-8 rounded-md object-cover shrink-0"
                    />
                  ) : att.category === 'video' ? (
                    <Film className="h-4 w-4 text-pico-accent shrink-0" />
                  ) : att.category === 'audio' ? (
                    <Music className="h-4 w-4 text-pico-accent shrink-0" />
                  ) : (
                    <FileText className="h-4 w-4 text-pico-accent shrink-0" />
                  )}
                  <div className="max-w-[160px] min-w-0">
                    <p className="truncate font-medium">{att.name}</p>
                    <p className="text-[11px] text-pico-muted truncate">{formatBytes(att.sizeBytes)}</p>
                  </div>
                  <button
                    type="button"
                    onClick={() => onRemoveAttachment(att.assetId)}
                    aria-label={`Remove ${att.name}`}
                    className="flex h-6 w-6 items-center justify-center rounded-md text-pico-muted hover:bg-pico-subtle hover:text-pico-ink"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                </div>
              ))}
            </div>
          )}

          {/* Universal (+) attachment menu popover */}
          {attachMenuOpen && (
            <div className="mb-2.5 rounded-2xl border border-pico-border bg-pico-surface p-2 shadow-sm">
              <div className="grid grid-cols-2 gap-1.5 sm:grid-cols-3">
                <button
                  type="button"
                  onClick={() => cameraInputRef.current?.click()}
                  className="flex min-h-[44px] items-center gap-2.5 rounded-xl px-3 text-left text-sm font-medium text-pico-ink hover:bg-pico-subtle"
                >
                  <Camera className="h-4 w-4 text-pico-accent shrink-0" />
                  Take a picture
                </button>
                <button
                  type="button"
                  onClick={() => imageInputRef.current?.click()}
                  className="flex min-h-[44px] items-center gap-2.5 rounded-xl px-3 text-left text-sm font-medium text-pico-ink hover:bg-pico-subtle"
                >
                  <ImageIcon className="h-4 w-4 text-pico-accent shrink-0" />
                  Choose image
                </button>
                <button
                  type="button"
                  onClick={() => videoInputRef.current?.click()}
                  className="flex min-h-[44px] items-center gap-2.5 rounded-xl px-3 text-left text-sm font-medium text-pico-ink hover:bg-pico-subtle"
                >
                  <Film className="h-4 w-4 text-pico-accent shrink-0" />
                  Choose video
                </button>
                <button
                  type="button"
                  onClick={() => audioInputRef.current?.click()}
                  className="flex min-h-[44px] items-center gap-2.5 rounded-xl px-3 text-left text-sm font-medium text-pico-ink hover:bg-pico-subtle"
                >
                  <Music className="h-4 w-4 text-pico-accent shrink-0" />
                  Choose audio
                </button>
                <button
                  type="button"
                  onClick={() => docInputRef.current?.click()}
                  className="flex min-h-[44px] items-center gap-2.5 rounded-xl px-3 text-left text-sm font-medium text-pico-ink hover:bg-pico-subtle"
                >
                  <FileText className="h-4 w-4 text-pico-accent shrink-0" />
                  Choose document
                </button>
                <button
                  type="button"
                  onClick={() => anyFileInputRef.current?.click()}
                  className="flex min-h-[44px] items-center gap-2.5 rounded-xl px-3 text-left text-sm font-medium text-pico-ink hover:bg-pico-subtle"
                >
                  <FolderOpen className="h-4 w-4 text-pico-accent shrink-0" />
                  Browse files
                </button>
              </div>
            </div>
          )}

          <form
            onSubmit={(e) => {
              e.preventDefault();
              if (canSend) onSend();
            }}
            className="flex items-end gap-2"
          >
            <button
              type="button"
              onClick={() => setAttachMenuOpen((prev) => !prev)}
              aria-label="Attach photos, videos, audio, or documents"
              aria-expanded={attachMenuOpen}
              className={`flex h-[52px] w-[52px] shrink-0 items-center justify-center rounded-2xl border transition-colors ${
                attachMenuOpen
                  ? 'border-pico-accent bg-pico-accent-soft text-pico-accent'
                  : 'border-pico-border bg-pico-canvas text-pico-ink hover:bg-pico-subtle'
              }`}
            >
              <Plus className="h-5 w-5" />
            </button>

            <textarea
              value={input}
              onChange={(e) => onInputChange(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.shiftKey) {
                  e.preventDefault();
                  if (canSend) onSend();
                }
              }}
              rows={1}
              placeholder="Ask PICO, type, or attach a file…"
              aria-label="Message PICO"
              className="min-h-[52px] max-h-36 flex-1 resize-none rounded-2xl border border-pico-border bg-pico-canvas px-4 py-3.5 text-[16px] text-pico-ink placeholder:text-pico-muted focus:border-pico-accent focus:bg-pico-surface transition-colors"
            />

            {input.trim().length > 0 || pendingAttachments.length > 0 ? (
              <button
                type="submit"
                disabled={isProcessing}
                aria-label="Send message"
                className="flex h-[52px] w-[52px] shrink-0 items-center justify-center rounded-2xl bg-pico-accent text-white hover:bg-pico-accent-hover disabled:opacity-50 transition-colors"
              >
                <ArrowUp className="h-5 w-5" />
              </button>
            ) : (
              <button
                type="button"
                onClick={onToggleMic}
                aria-label={isListening ? 'Stop listening' : 'Speak to PICO'}
                className={`flex h-[52px] w-[52px] shrink-0 items-center justify-center rounded-2xl transition-colors ${
                  isListening
                    ? 'bg-pico-danger text-white'
                    : 'bg-pico-accent text-white hover:bg-pico-accent-hover'
                }`}
              >
                {isListening ? <MicOff className="h-5 w-5" /> : <Mic className="h-5 w-5" />}
              </button>
            )}
          </form>
        </div>
      </div>
    </div>
  );
}
