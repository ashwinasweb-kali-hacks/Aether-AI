# Aether AI — engineering decisions

- **Three brains, one pipeline**: `ChatBackend` selects only the generation step.
  History, prompt assembly, memory retrieval/extraction, attachments and
  persistence are shared, which is what keeps context when the model switches.
  Live/camera/screen/speech never consult the selector.
- **One cloud client, two providers**: NVIDIA NIM and Inferway speak the same
  OpenAI-compatible dialect, so `CloudChatClient` is parameterised by
  `CloudProvider` instead of duplicating the SSE/retry/cancel logic. Provider
  differences (usage reporting, error bodies, timeouts) are flags or mappings
  inside that class.
- **Cloud transport without dependencies**: `HttpURLConnection` + `org.json`
  instead of OkHttp/Retrofit (APK size and offline build constraints), with SSE
  parsing, a manual retry loop and cancellation by disconnecting the socket.
- **NEMETRON and QWEN thinking disabled**: both models stream reasoning first and
  can hit the token cap before producing visible content (Inferway streams only
  `reasoning` without it); the client always sends
  `chat_template_kwargs {"enable_thinking": false}`.
- **Provider config is verified, not guessed**: base URLs and model IDs came from
  each provider's authenticated `/v1/models` listing and a live chat completion.
  No daily quota value is hardcoded because Inferway documents none; the app
  counts its own requests/tokens locally and displays the server's last
  `x-ratelimit-*` report verbatim.
- **No silent model switching**: quota exhaustion, 429s and auth failures produce
  a short error and a manual "Switch to AETHER" action. The app never buys
  credits or picks another model on its own.
- **Key handling**: AES-GCM key in the Android Keystore, one ciphertext slot per
  provider in prefs (`nvidia_key_cipher` kept for migration,
  `inferway_key_cipher` added). `security-crypto` was skipped (deprecated, extra
  dependency); keys are never compiled in.
- **Rate limiting client-side first**: a shared sliding-window limiter per
  provider (NVIDIA 35 RPM, Inferway 60 RPM default) stops bursts before they
  reach the API, and a 429 penalises that provider's window; retries then honour
  `Retry-After` with exponential backoff.
- **Privacy defaults**: sensitive memories are excluded from cloud retrieval,
  retrieved memory/older history/document text is PII-redacted before sending,
  and the current user message is sent as typed (the user knows what they wrote).
  Memory sharing to the cloud is a separate toggle.
- **Memory extraction must not depend on the local model**: once NEMETRON can
  unload the GGUF, `MemoryOrchestrator` gets an optional cloud generator and
  keeps extracting/consolidating with whichever brain is resident.
- **RAM lifecycle**: selecting any cloud brain unloads the chat engine (never
  while Live is active, never deletes files); selecting AETHER reloads it.
  Switching is blocked mid-generation so a half-streamed turn cannot be orphaned.
- **Errors stay small and actionable**: cloud failures map to short human text
  and offer "Switch to AETHER" without losing history; partial streamed text is
  saved on cancel rather than discarded. Server JSON bodies are never shown to
  the user — only short plain-text details are appended.
- **No duplicate citations**: the system prompt tells the model to cite its
  sources, so the app only appends its own "Sources consulted" footer when the
  reply did not cite anything itself.
- **Regenerate is real**: the previous `retryLast()` was unused; the trailing
  assistant message is deleted and the last user turn re-streamed on the
  selected backend.
- **Inference**: llama.cpp b1.1.1 vendored, CPU ARM64 with NEON + dotprod + i8mm.
  Vulkan was left out of the first build: a broken GPU path is worse than an
  honest CPU path, and the Models screen states the backend plainly. Adding
  Vulkan is a later, benchmark-driven change.
- **One engine handle, serialised**: model load/generation/extraction share a
  single native handle behind a mutex. Memory extraction reuses the same model
  after the reply finishes instead of loading a second model (RAM on an 8 GB
  phone is the binding constraint).
- **KV prefix cache**: the longest common token prefix with the previous turn is
  kept via `llama_memory_seq_rm`, so the system prompt and prior turns are not
  re-evaluated from scratch every message.
- **Sampling chain** (temp → top_k → top_p → min_p → dist) reproduces the spec:
  0.7 / 0.9 defaults, configurable in Settings. `llama_batch_init` remains in use
  because it is stable in this tag.
- **Chat template** from the GGUF metadata via `llama_chat_apply_template`, with
  a manual fallback for models that ship no template. Vision turns insert the
  mtmd media marker into the user text.
- **Embeddings**: multilingual-e5-small Q8_0 with `query:` / `passage:` prefixes,
  mean pooling and L2 normalisation in native code.
- **Storage**: plain `SQLiteOpenHelper` rather than Room, to keep FTS5 triggers,
  int8 vector blobs and the entity/edge graph in a single explicit schema with no
  codegen. Vectors are int8 + scale; cosine is brute force over candidate rows.
  This is exact and adequate for tens of thousands of memories; a graph/ANN index
  is a later optimisation, not a correctness requirement.
- **Privacy**: sensitive memories encrypted with an AES-GCM key in the Android
  Keystore. Deletions write a normalised-content fingerprint so consolidation
  cannot relearn a deleted fact.
- **Voice**: Android `SpeechRecognizer` requests on-device recognition first but
  the device may route to a network service; Settings reports the actual service
  name and capability instead of claiming "offline". TTS uses the system engine.
- **Memory architecture**: implemented exactly to the supplied `memory.md`
  interface (types, retrieval, consolidation, graph, privacy controls) with no
  additional proprietary layer, as requested "at this stage".
- **UI**: AMOLED black, accent `#5278FF`, no Task/Chat tabs, three-dot streaming
  indicator only, full drawer + screens. Buttons that cannot work yet are
  disabled and explain why rather than faking progress.
- **Build isolation**: every path (JDK, Gradle, SDK/NDK, Gradle home, temp,
  models) is on `D:`; nothing is written to `C:` by the build.
