# Aether AI — progress log

## 2026-12-15

### Added: third chat brain (QWEN via Inferway)

- Verified against the provider before coding: `GET https://api.inferway.ai/v1/models`
  with the account key returns `qwen/qwen4-35b-a3b-uncensored`
  (`context_length` 1,048,576, `supports_chat_completions: true`, self-hosted).
  The candidate base URL was correct; `inferway.ai/api/v1` and
  `api.inferway.com` are not. `/v1/credits`, `/v1/usage`, `/v1/me` return 404, so
  there is no documented daily-quota endpoint to read.
- OpenAI-compatible in practice: SSE `data:` chunks with `delta.content`,
  `usage` on the final chunk when `stream_options.include_usage` is set, images
  as `image_url` data URIs (a real JPEG was read back as `AETHER-42`), and
  `chat_template_kwargs.enable_thinking=false` is required — with thinking on,
  the stream carries only `reasoning` and no visible answer.
- Response headers report `x-ratelimit-limit: 1200`, `x-ratelimit-remaining`
  and a Unix `x-ratelimit-reset` (~60 s window). No daily quota was claimed.
- `cloud/CloudProvider.kt`: per-provider config (id, vendor, display name, base
  URL, model ID, key label + placeholder) for NVIDIA and Inferway.
- `cloud/CloudChatClient.kt` replaces `NemotronClient`; one class serves both
  providers with vendor-aware errors. Adds `stream_options` for Inferway only,
  429/5xx retry with `Retry-After`, and explicit mappings for 401/403, 402,
  404/model-missing, quota and context-overflow bodies. `CloudReply` now carries
  the server rate report.
- `cloud/CloudCredentials.kt`: per-provider ciphertext slots (`nvidia_key_cipher`
  kept for migration, `inferway_key_cipher` new) under the same Keystore alias.
- `cloud/CloudUsage.kt`: per-provider daily request/token counters (local
  observation) plus the freshest `x-ratelimit-*` report.
- `ChatBackend`: `AETHER`, `NEMETRON`, `QWEN` (provider-bound, subtitle and
  key prompt derived from the provider).
- `ChatUiState`: `configuredBackends` set; `cloudConfigured`, `canChat` and the
  model menu now derive from the selected backend's key.
- `ChatViewModel`: cloud generation, document summaries and memory extraction
  all route through the selected provider's client; usage recorded per turn;
  cancel disconnects both clients; system prompt names the active vendor.
- Settings → Developer: one reusable *Cloud chat models* card per provider
  (key with eye toggle, Save/Test/Remove, RPM slider, today's usage, server rate
  line, honest free-tier note) plus shared redaction/memory toggles.
- `SettingsStore.inferwayRpm` (default 60) and a second rate limiter; model
  selector lists all three options with per-option key status.

### Verified on device (QWEN, RMX3853, Android 16)

- `:app:assembleDebug` → `BUILD SUCCESSFUL`; APK installed over the existing app.
- Inferway card: key saved ("API key stored encrypted in the Android Keystore"),
  Test connection → `Connected · qwen/qwen4-35b-a3b-uncensored · 5518 ms`.
- Selector lists AETHER / NEMETRON / QWEN with per-option key status; switching
  NEMETRON → QWEN → AETHER (local reload) → QWEN keeps one conversation.
- QWEN streaming turns logged 998–4847 ms, 1194→34 … 1882→69 prompt/completion
  tokens; emotion-free multi-turn chat completed.
- Memory continuity: with QWEN selected it recalled movie taste and "you like
  Thirukkural" from the shared database, and read the attached image
  `aethervtest.jpg` as "Aether 42" (505 prompt / 9 completion tokens).
- Stop mid-stream keeps the partial answer and returns the composer to Send.
- Wrong key → "Inferway rejected the API key. Check it in Settings → Developer."
  with a **Switch to AETHER** action; the message stays in the chat. Real key
  restored and re-tested → Connected.
- Today's usage line populated (7 requests · 8313 in / 681 out tokens) and the
  server rate line reads `Server reports 1199/1200 requests left` with no bogus
  "resets in 0s".
- Force-stop + relaunch resumes with QWEN selected; no FATAL/ANR from the app
  (crash buffer only shows Gboard native crashes).

### Previously added: second chat brain (NVIDIA NEMETRON)

- `chat/ChatBackend.kt`: `AETHER` (local) and `NEMETRON` (cloud) enum with
  display labels; persisted in `SettingsStore.chatBackend`.
- `cloud/CloudCredentials.kt`: API key encrypted with an AES-GCM key held in the
  Android Keystore (alias `aether_cloud_key`), ciphertext in prefs. No
  `security-crypto` dependency, no key in source or APK.
- `cloud/RateLimiter.kt`: shared sliding-window limiter, default 35 RPM,
  `penalize()` on HTTP 429.
- `cloud/PiiGuard.kt`: redacts emails, card numbers, Aadhaar, phone numbers and
  token-looking URL params from retrieved memory, older history and documents.
- `cloud/CloudChatClient.kt` (originally `NemotronClient.kt`): `HttpURLConnection` +
  SSE streaming against `https://integrate.api.nvidia.com/v1`, model
  `nvidia/nemotron-3.5-super-vl-120b-a12b`, `enable_thinking=false`,
  image parts as JPEG data URIs, 20 s connect / 120 s read timeouts, up to 3
  retries with exponential backoff honouring `Retry-After`, cancel by disconnect,
  `complete()` for non-streaming helpers, `probe()` for the test button.
- `cloud/ImagePayload.kt`: downscales `VisionImage` pixels to ≤1280 px JPEG data
  URIs so cloud vision reuses the same attachment pipeline.
- `MemoryOrchestrator`: optional cloud generator used only when the local engine
  is released; extraction and conflict resolution keep running in NEMETRON mode;
  `retrieve(..., excludeSensitive = true)` for cloud turns.
- `ChatViewModel`: `backend`, `cloudConfigured`, `errorCanFallback`, computed
  `canChat`/`visionAvailable`; `selectBackend()` releases the local model for
  cloud (never while Live is active) and reloads it on the way back; shared
  `streamReply()` builds either the llama.cpp template or OpenAI-style messages
  from the same history/memory/document context; real `regenerate()` replacing
  the unused `retryLast()`; cloud-aware error text with a fallback action.
- `ui/ModelSelector.kt`: chip in the chat header with status dot, floating
  dropdown (checkmark, animated open/close, outside-tap dismiss, theme-aware),
  footer stating that Live/camera/screen/speech stay on-device.
- Settings → Developer: NEMETRON section (key field, Save/Test/Remove, RPM
  slider, redaction and memory-share toggles, honest privacy text).
- Corrected the About/README claims: the app is offline by default, not
  "no network calls ever".

### Verified on device (RMX3853, Android 16)

- `:app:assembleDebug` → `BUILD SUCCESSFUL`; APK installed over the existing app.
- Key saved through the settings field (typed via adb, stored encrypted) and
  **Test connection** returned
  `Connected · private/nvidia/nemotron-3.5-super-120b-a12b · 593 ms`.
- Selector shows AETHER / NEMETRON with subtitles, checkmark and the
  "Chat only…" note; selection persists across app restarts.
- AETHER chat unchanged: local reply streamed for a real question; `Regenerate`
  action works.
- Switch to NEMETRON released the local model (PSS dropped to ~89 MB) and a
  cloud turn answered in 642 ms (442 → 18 tokens) using 4 retrieved memories.
- Memory continuity across the switch: asked in NEMETRON "What is my name and
  what do I like?" → "Your name is Avinash, and you like Thirukural." (fact
  learned by the local model in the same conversation).
- Cloud vision through the UI: attached a generated image containing
  `AETHER-42` → NEMETRON replied "It's a white image with black text that reads:
  AETHER-42" with the attachment listed under *Sources consulted*.
- Cloud document analysis through the UI: attached `falcon.txt` and asked for
  the code name and launch city → "Nightjar" and "Coimbatore" in 987 ms with
  4 retrieved memories.
- Invalid-key path: with a deliberately wrong key saved, a NEMETRON turn showed
  the small dialog "NVIDIA rejected the API key. Check it in Settings →
  Developer." with a **Switch to AETHER** action; history stayed intact.
- Switching back to AETHER auto-reloaded the local model (progress in the chip)
  and the same conversation continued with a local reply.
- No FATAL/ANR from the app during the session.

### Polish found while testing

- The reply footer repeated "Sources consulted" when the model already cited
  its sources; `sourceFooter()` now skips the footer in that case.
- Cloud errors leaked the raw JSON body (e.g. `{"status":403,...}`) for auth
  failures; `NemotronClient` now throws short human sentences and only appends
  a server detail when it reads like plain text.
- The API-key field gained an eye toggle. Note for adb testing: this device's
  password fields duplicate `input text`/`input keyevent` input three times, so
  the key must be typed in a normal field, copied, and pasted (or typed with the
  key visible).

### Not yet verified (needs the phone back on the same Wi-Fi / USB)

- Airplane-mode AETHER turn (the local path makes no network calls, but the
  offline-on-device run has not been repeated on this build).
- A live 429 with penalty/backoff (the client-side limiter makes it hard to
  provoke; the retry code is exercised only by reading).
- Live conversation / camera / screen sharing started while NEMETRON is
  selected (the selector is not read by those pipelines, and switching is
  blocked while Live is active; still to be exercised by hand).

## 2026-12-13

### Built
- Gradle/AGP/Kotlin project on `D:` only (JDK 17, Gradle 8.7, SDK 36, NDK 29).
- Vendored llama.cpp `196ccf48fc73` (b1.1.1) with MTMD, CPU-only arm64-v8a build
  (NEON, dotprod, i8mm), OpenMP off, tools/examples off.
- JNI engine `aether_jni.cpp`: model + mmproj load with progress, chat template
  application, sampler chain (temp/top-k/top-p/min-p/dist), streaming token
  callback (UTF-8 safe), cancel, KV prefix reuse via `llama_memory_seq_rm`,
  vision turn through `mtmd_bitmap_init`, embedding (e5, mean pool, L2 norm),
  stats JSON.
- Kotlin layers: `LlamaEngine` (streaming decoder, SamplingParams, GenerationStats,
  ModelInfo), `ModelManager` (SAF import with progress, kind detection,
  projector/embedder discovery, benchmark storage), `EmbeddingEngine` (prefix +
  cache), `AetherDb` (SQLite + FTS5 + triggers), `ConversationRepository`,
  `SettingsStore`, `MemoryCrypto` (Keystore AES-GCM), `MemoryStore` (8 categories,
  int8 vector column, hybrid search, graph tables, history, tombstones),
  `MemoryOrchestrator` (retrieval block, prompt extraction with duplicate/
  update/conflict resolution, consolidation, entity extraction),
  `ConsolidationWorker`, `VoiceController` (SpeechRecognizer + TTS + RMS
  amplitude), `AppContainer`.
- Compose UI: theme (AMOLED black, accent param), components (three-dot loader,
  amplitude wave, markdown renderer, chips, stat pills), Home, Chat, Models,
  Memory, Settings, drawer + navigation. No placeholder buttons: every control
  calls a real backend or is disabled with a stated reason.

### Verified
- `:app:assembleDebug` succeeds (`BUILD SUCCESSFUL`), native target builds.
- APK installs on RMX3853 (Realme GT 6T, Android 16).
- Models pushed to `/sdcard/Android/data/com.aether.ai/files/models/`:
  chat 2,497,281,696 B, mmproj 453,974,304 B, e5 132,439,008 B.
- On-device: model loads (~40 s) and reports "Engine ready, 4.02B params,
  2.49 GB, vision" with the VISION chip — so the mmproj projector is live.
- Real streaming generations measured at 7.4–9.0 tok/s decode, ~27 tok/s warm
  prefill (see BENCHMARKS.md). No fabricated numbers.
- Memory pipeline observed working end to end: retrieval ("1–2 memories used"
  in the composer) and automatic extraction (Memory screen shows extracted
  semantic/procedural memories with entities and importance).
- Memory screen renders stats, category filters, search, per-item edit/pin/
  delete, privacy toggles and delete-all confirmation.
- Status/navigation insets fixed: content no longer sits under the system
  status bar (the menu icon is tappable).
- No FATAL/ANR from the app across the session; only a normal cached-process
  death when Android reclaimed background RAM.

### Gotcha found on device
- If models are pushed **before** the app has ever created its `models` folder,
  adb creates it owned by `shell` and the app cannot list it (shows "No model
  installed"). Fix once:
  `adb shell chmod -R 0777 /sdcard/Android/data/com.aether.ai/files/models`.

### Known limitations
- CPU backend only; Vulkan not compiled. Benchmark screen reports measured tok/s.
- Speech recognition may use a network service if the device lacks an offline
  language pack; the Settings → Voice input section reports what the device
  exposes.
- The model is a community fine-tune; its quality/licence belong to the importer.

## 2026-12-15

### Fixed: NVIDIA Omni not connecting in Live Online mode

Root causes found and fixed:

- **`LiveModeSelector`** disabled the Online option when its one-shot internet check
  came back false, and a backdrop-click handler swallowed taps. Fixed: Online is
  now always selectable with a "no internet detected" hint; popup is a proper
  centered modal; card taps are no longer swallowed; Cancel closes without
  starting.
- **`SettingsScreen.CloudProviderCard`** called `container.cloudClient(GROQ)`,
  which threw ("Groq has no chat client") the moment Settings composed — crashing
  the app when opening Settings → Live. Fixed: `AppContainer.cloudClient()` now
  returns `CloudChatClient?` (null for GROQ); `CloudProviderCard` probes Groq via
  `container.groqStt.probe()` and uses `settings.groqRpm` for its limiter. Added
  `SettingsStore.groqRpm` (default 30).
- **`LiveScreen.kt`** status line showed `Preparing the offline Live model…`
  even for `liveMode == LiveMode.ONLINE`. Fixed: shows `Connecting online live…`
  for ONLINE mode.

### Verified on device (RMX3853, Android 16, wireless adb)

- `:app:assembleDebug` → `BUILD SUCCESSFUL`; APK stream-installed over existing app.
- Settings → Live Conversation opens without crashing (GROQ card no longer throws).
- Groq key saved via Settings → Live (visible-field toggle + plain `input text`,
  never password field — this device triples adb input on password fields).
- Key verified valid against `https://api.groq.com/openai/v1/models` → HTTP 200.
- Live screen: chip shows **ONLINE**, status reads "I'm listening, Avinash" /
  "Speak whenever you're ready" — NVIDIA Omni live session started successfully.
- No FATAL/ANR in logcat during Online startup.

### Remaining (not yet verified)
- End-to-end online voice turn: Groq STT → NVIDIA stream → Edge TTS (EdgeTtsClient
  is still a placeholder HTTP/PCM contract; neural voice transport unverified).
- Camera/screen frame submission to NVIDIA Omni in live mode.
- Interruption, fallback notices, quota/rate tracking, Dynamic Island state,
  resource cleanup in online mode.
- Regular-chat regression after the `cloudClient()` nullable change.

## Next checks
- Vision turn with a real photo (attach → mmproj path) — projector is loaded,
  but the image round trip still needs a hands-on test.
- Measured benchmark via the Models screen "Benchmark" button.
- Memory extraction + consolidation run from a real conversation (extraction
  observed; consolidation button not yet exercised).
- Embedding quality spot-check (retrieval is working; similarity sanity check
  pending).
