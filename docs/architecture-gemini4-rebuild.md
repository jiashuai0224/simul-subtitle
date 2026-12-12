# LiveTrans — Gemini 4 Native Translation Architecture

> Status: architecture baseline for the rebuild. This document supersedes the legacy ASR → text-MT pipeline design.

## 1. Product boundary
- Android is the first delivery target.
- One product flow supports TikTok LIVE and ordinary media playback.
- Audio is captured by platform adapters; model, transcript coordination, persistence, and presentation are platform-independent.
- Gemini 4 Live Translate is the primary and only speech-understanding/translation engine in this delivery line. No silent fallback to ReazonSpeech, Whisper, sherpa-onnx, or a separate text-MT queue.
- Source language is automatic; target language defaults to Simplified Chinese.
- Media identity changes create a new isolated session and clear that media's live transcript/history view. Pause/resume does not create a new identity.

## 2. New runtime topology
```text
Android capture adapters
  ├─ TikTok LIVE room lifecycle adapter (LSPosed / app integration)
  └─ Android playback/media-session adapter
             │ PCM frames + monotonic timestamps
             ▼
       MediaSessionController
             │ SessionToken(epoch, mediaIdentity)
             ▼
       LiveTranslationEngine (Gemini 4 Live Translate)
             │ typed model events; no UI or database access
             ▼
       SubtitleCoordinator
         ├─ transcript revision ledger
         ├─ stable segment boundary policy
         ├─ source/translation pairing
         ├─ duplicate + stale-event rejection
         └─ commit decisions
             │ committed segment / live draft
             ├──────────────► SubtitleRepository (durable)
             └──────────────► SubtitlePresenter (overlay/history)
```

## 3. Module ownership
### domain/
- MediaIdentity, SessionToken, SubtitleSegmentId
- TranscriptRevision, SubtitleSegment, SegmentStatus
- LiveTranslationEvent and TranslationSessionState
- No Android, WebSocket, JSON, database, or view dependencies.

### engine-gemini/
- LiveTranslationEngine contract and Gemini implementation.
- Owns WebSocket setup, PCM serialization, protocol parsing, reconnect/backoff, session refresh, and model capability validation.
- Emits typed events with model event IDs / sequence metadata where available.
- Never writes history and never calls UI callbacks.
- Reconnect is transport recovery, not semantic completion. It must not turn unfinished text into a final segment.

### subtitle-coordinator/
- Owns segment IDs, revisions, source/target pairing, interim/final transitions, stable boundaries, deduplication, and stale-session rejection.
- Interim updates revise the same segment; they do not append new history rows.
- A stable segment can be committed before the model turn ends. turnComplete is a hint, not the sole segmentation trigger.
- A final/committed segment is immutable to later interim events.
- Translation without a matching source is held briefly and reconciled by correlation/sequence; mismatched pairs are never shown as a valid pair.

### media-session/
- Owns session epochs and media identity.
- Switching media atomically invalidates the old token before starting the next engine session.
- Every asynchronous event carries its originating token; old-token events are discarded.
- LIVE and ordinary video use the same lifecycle contract. Their identity adapters differ, not their downstream pipeline.

### storage/
- Persists only committed segments.
- Commit is idempotent by (sessionId, segmentId, finalRevision).
- A reconnect or UI recreation cannot erase committed history.
- A media identity switch starts a new history scope and clears the previous media's active transcript/history according to the product rule.

### android-app/
- Capture adapters, foreground service, projection/permissions, LSPosed integration, overlay, settings, and export.
- UI observes presenter state; it does not own segmentation, translation, or persistence decisions.

## 4. Event and state rules
1. All events are tagged with a SessionToken containing a monotonically increasing epoch.
2. The coordinator rejects events whose token is not the active token.
3. Model partials update a segment by stable ID and increasing revision.
4. Source and target text are maintained as separate fields of the same segment; no positional pairing by arrival order alone.
5. Segment commit requires a complete pair and a coordinator commit decision. If the model does not provide reliable correlation IDs, the engine adapter must create deterministic turn/sequence correlation and the coordinator must enforce bounded pairing windows.
6. Commit is persisted before the UI is told that the segment is durable.
7. Transport reconnect preserves already committed rows and discards only uncommitted model buffers; it does not synthesize final events.
8. Media switch invalidates the previous epoch immediately, clears current display/history scope, then connects the new session without waiting for old network teardown.
9. Lyrics/music suppression is an internal confidence-based policy. No user-facing toggle is introduced; ordinary speech must not be discarded merely because it is rhythmic or musical.

## 5. Latency and segmentation policy
- Render low-latency draft updates as soon as a valid source/translation pair exists.
- Promote stable clauses incrementally using punctuation, model completion metadata, elapsed audio duration, and bounded silence/VAD signals where useful.
- Do not wait for a full long utterance or turnComplete to show/commit earlier stable clauses.
- Keep the trailing unstable clause editable until the model revises or stabilizes it.
- Avoid splitting solely on a fixed timer; use semantic and timing signals together.
- Bound every in-memory queue and expose queue depth / dropped-event counters in diagnostics.

## 6. Diagnostics
Structured, local, privacy-safe events include audio frame timestamps, sample rate, capture gaps and buffer depth; engine connect/setup/first-event latency, reconnect reason, model event type and sequence; coordinator revisions, pair wait time, duplicate/stale rejection, commit latency; repository write latency; overlay render latency and active session epoch.

Never log API keys, authorization headers, raw audio, or transcript text by default.

## 7. Failure semantics
- Network failure: keep committed history; invalidate incomplete engine buffers; reconnect with bounded exponential backoff.
- Session refresh / server go-away: same semantics as network recovery, never force-finalize drafts.
- Model emits only one side of a pair: keep it pending within a bounded window, then surface a diagnosable incomplete-pair event rather than fabricating the other side.
- Media switch: old callbacks become invalid synchronously before new audio is accepted.
- App/service shutdown: persist already committed segments; unfinished drafts remain unfinished and are not written as final history.

## 8. Rebuild sequence
1. Freeze the legacy pipeline as reference-only; do not extend its abstractions.
2. Define domain contracts and deterministic coordinator tests.
3. Implement the Gemini engine against the current official protocol and protocol fixtures.
4. Implement media-session epochs and stale-event isolation.
5. Add durable repository and idempotent commit tests.
6. Connect Android capture and overlay adapters.
7. Add end-to-end tests for continuous speech, multilingual input, revisions, reconnect, duplicate events, and media switching.
8. Build and inspect the APK, verify signing, and only then provide a test artifact.

## 9. Explicitly out of scope for reuse
The following legacy concepts are not architectural foundations for this rebuild: LiveAsr, ASR→MT Pipeline, legacy CaptionSession, old Segmenter/LiveInterimSegmenter, local ASR fallback, and a separate text-translation executor. Any useful low-level code must be re-evaluated and rewritten behind the new contracts rather than imported as-is.

## 10. Android integration now being built

- `android-app/` is the clean application entry point and depends only on the new domain, engine, coordinator, media-session, storage, and audio-capture modules.
- `audio-capture-android/` exposes the `PcmAudioSource` port. The current Android source uses MediaProjection playback capture at 16 kHz, mono, PCM16, in approximately 100 ms frames.
- `CompositePcmAudioSource` supports selecting one source per active media identity so Android playback capture and a future hook-fed source cannot double-submit the same audio.
- Ordinary media identity is observed through `MediaSessionManager`, including metadata and playback-state changes.
- TikTok LIVE room lifecycle is detected through the LSPosed entrypoint and a validated room-event receiver. The hook identifies room entry/exit; the current audio path remains Android playback capture, as in the reference branch.
- The capture bridge stamps frames with monotonic audio timestamps. The session controller rejects frames captured before the current media identity was activated.
- API keys are encrypted with an Android Keystore AES-GCM key; they are not written to diagnostics.
- The subtitle path consumes `serverContent.outputTranscription.text`. Gemini's generated 24 kHz speech audio is intentionally ignored because this product renders text subtitles, not translated voice playback.
- The target language code is `zh-Hans` (Simplified Chinese); source language detection remains automatic.

The legacy `:app`, `:core`, and `:desktop` modules are being removed from the active Gradle build after the new application passes its complete build. They are not dependencies of the new application.
