# Aether AI — offline-first multimodal assistant for Android

A private assistant that runs on the phone by default: a local GGUF language
model through llama.cpp + libmtmd, on-device embeddings, and a local cognitive
memory system. No account and no telemetry. Chat can optionally switch to a
hosted cloud model — NVIDIA Nemotron or Inferway Qwen — while everything else
stays on-device.

- Target device: Realme GT 6T (Snapdragon 7+ Gen 3, 8 GB RAM, Android 16)
- Model: Qwen3-VL-4B derivative, Q4_K_M GGUF + matching `mmproj` vision projector
- Cloud brains (opt-in, separate keys): `nvidia/nemotron-3.5-super-vl-120b-a12b`
  via NVIDIA NIM and `qwen/qwen4-35b-a3b-uncensored` via Inferway, both
  OpenAI-compatible with the user's own API key
- Embeddings: `multilingual-e5-small` Q8_0 (documents + queries)
- UI: Jetpack Compose, AMOLED black, accent `#5278FF`

## One assistant, three interchangeable brains

The chat header has a model selector with three options:

| Option | Backend | Runs where |
| --- | --- | --- |
| AETHER | `Qwen3-VL-4B` GGUF through llama.cpp | phone, offline |
| NEMETRON | NVIDIA Nemotron 3.5 Super VL | NVIDIA API (needs a key) |
| QWEN | Inferway Qwen4 35B A3B Uncensored | Inferway API (needs a key) |

All three brains share the same conversation history, SQLite memory store,
attachments and documents, so switching keeps context. The selector affects
normal chat only — Live conversation, camera, screen sharing, speech
recognition and text-to-speech always use the local pipeline.

## What is actually implemented

| Area | Status |
| --- | --- |
| llama.cpp CPU inference (ARM NEON + dotprod + i8mm) | implemented, real streaming tokens |
| KV prefix caching between turns | implemented (common-prefix reuse) |
| Vision input through libmtmd | implemented (image → RGB → `mtmd_bitmap_init`) |
| Sampling (top-k / top-p / min-p / temp) | implemented |
| Multilingual embeddings (e5, mean pooling, L2) | implemented |
| Conversations + messages (SQLite) | implemented |
| 8-type memory store + FTS5 + int8 vector column | implemented |
| Knowledge graph (entities, weighted edges) | implemented |
| Memory extraction / conflict handling / consolidation | implemented (prompt-driven, on-device) |
| Sensitive-memory field encryption (Keystore AES-GCM) | implemented |
| Voice input (Android SpeechRecognizer) | implemented, honesty about cloud fallback |
| TTS (Android TextToSpeech) | implemented |
| Model import (SAF), listing, activation, benchmark | implemented |
| Chat model selector (AETHER / NEMETRON / QWEN), persisted | implemented |
| NVIDIA NIM + Inferway streaming, vision, documents, retries, 429 backoff | implemented |
| API key per provider in Android Keystore (AES-GCM, no plaintext on disk) | implemented |
| Shared client-side rate limiter (NVIDIA 35 RPM, Inferway 60 RPM) | implemented |
| Daily request/token counter per provider, shown in Settings | implemented, local count |
| PII redaction of retrieved memory/history before cloud calls | implemented, default on |
| Regenerate reply (either brain) | implemented |
| Vulkan GPU backend | **not built** — CPU only, stated in-app |
| Custom memory architecture beyond the supplied spec | intentionally out of scope |

## Build

All toolchain paths live on `D:`.

```powershell
$env:JAVA_HOME="D:\tv\.toolchain\jdk\jdk-17.0.21+9"
$env:ANDROID_HOME="D:\tv\.toolchain\sdk"
$env:ANDROID_SDK_ROOT="D:\tv\.toolchain\sdk"
$env:GRADLE_USER_HOME="D:\mobileassistant\.gradle"
cd D:\mobileassistant
D:\tv\.toolchain\gradle-8.7\bin\gradle.bat :app:assembleDebug
```

`native/llama.cpp` is vendored at commit `196ccf48fc73` (b1.1.1) and linked via
`app/src/main/cpp/CMakeLists.txt` with `LLAMA_BUILD_MTMD=ON`, tools/examples off,
OpenMP off, `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod+i8mm`, Vulkan off.

## Install models

The app reads `models/*.gguf` from its external files dir:

```
/sdcard/Android/data/com.aether.ai/files/models/
```

Push directly:

```powershell
adb push qwen3-vl-4b-heretic-Q4_K_M.gguf /sdcard/Android/data/com.aether.ai/files/models/
adb push mmproj-Qwen3VL-4B-Q8_0.gguf   /sdcard/Android/data/com.aether.ai/files/models/
adb push multilingual-e5-small-q8_0.gguf /sdcard/Android/data/com.aether.ai/files/models/
```

Or import through the in-app `Models → Import GGUF file` picker (SAF copy with
progress and free-space check).

If you push models before the app has ever run, the `models` folder may be owned
by the `shell` user and the app cannot list it. Fix once with:

```powershell
adb shell chmod -R 0777 /sdcard/Android/data/com.aether.ai/files/models
```

## Enable a cloud brain (optional)

Both cloud providers live under Settings → Developer Mode → *Cloud chat models*.
Each has its own key slot, connection test and request limit.

| Provider | Model ID | Key format |
| --- | --- | --- |
| NVIDIA NIM | `nvidia/nemotron-3.5-super-vl-120b-a12b` | `nvapi-…` |
| Inferway | `qwen/qwen4-35b-a3b-uncensored` | `inferway_live_…` |

1. Paste the provider key into its card and press **Save key**. It is encrypted
   with an AES-GCM key that never leaves the Android Keystore; the APK and the
   source contain no key.
2. Press **Test connection** — it sends a one-line chat completion and shows the
   model name and round-trip time the server reports.
3. Pick NEMETRON or QWEN in the chat header selector.

Privacy model while a cloud brain is selected: the memory database, conversations
and model files stay on the phone. Each cloud turn sends the current message, the
retrieved memory block, recent history and any attached document text or image.
Retrieved memory/history/attachments are PII-redacted before sending (toggle),
memories flagged sensitive are never retrieved for cloud turns (toggle for
sharing memory at all). Selecting a cloud brain releases the local model from RAM
(unless Live is running) and the model files stay installed; switching back to
AETHER reloads them automatically.

The Settings cards also show how many requests and tokens this device sent today
(a local count, not a billing statement) and the last `x-ratelimit-*` report the
provider returned. Free-tier limits are enforced by the provider; the app backs
off on HTTP 429 and never buys credits or switches models on its own.

## Limitations (honest list)

- CPU-only inference. Measured on the GT 6T: **7.4–9.0 tok/s decode**, ~27 tok/s
  warm prefill, ~40 s model load (see `BENCHMARKS.md`). These are real numbers
  from the app, not estimates.
- The bundled demo model is a community "heretic" fine-tune; its quality and
  licence are the importer's responsibility.
- The vision projector must match the model's vision architecture. Loading a
  mismatched projector fails at `mtmd_init_from_file` and is reported.
- Speech recognition may be routed to a network service by Android if no
  offline language pack is installed. The app requests offline recognition and
  reports what the device provides.
- "Live" data (news, weather, prices) is not available offline and the model is
  instructed to say so.
- NEMETRON and QWEN are trial/free-tier APIs: requests are subject to each
  provider's rate limits and availability. The app backs off on HTTP 429, shows
  the provider's error in one short sentence, and offers a one-tap switch back to
  AETHER on any cloud failure, keeping the conversation intact.
- The NVIDIA and Inferway endpoints are not owned by this app; their retention
  policies are the providers'. That is why cloud mode is opt-in, redacted by
  default and never used by Live/camera/screen/speech.

## AI disclosure

I used AI coding tools (Antigravity IDE, OpenCode, Codex, GitHub Copilot) to help write parts of this code.
I reviewed the code, built the app and tested it on my Realme GT 6T phone.
