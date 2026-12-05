# Clio Pet — Android Floating Overlay AI Assistant

A native Android "pet" that lives on top of every other app as a floating overlay. Tap it and a
translucent chat sheet opens; it answers either from an **on-device GGUF model** (llama.cpp over
JNI, fully offline) or from an **OpenAI-compatible cloud streaming API**, with a hard split
between which tools each brain is allowed to use.

Written in plain Kotlin against framework APIs only — no AndroidX, no Jetpack Compose, no
third-party runtime dependency. The whole client is a handful of small, readable files.

> This repository is the cleaned, publishable snapshot of a working prototype (v0.7.4) that was
> built and run on a foldable Android device. Personal identifiers, absolute build paths, private
> network addresses and the prebuilt native binary were stripped out before publication. See
> [Sanitization](#sanitization).

---

## What it does

- **Floating overlay pet** — a transparent, non-focusable window (`TYPE_APPLICATION_OVERLAY`)
  hosted by a foreground service (`FOREGROUND_SERVICE_SPECIAL_USE`). Draggable, tap to open the
  chat sheet, idle animations keep playing inside the window without stealing touches.
- **Foldable-aware positioning** — the pet's position is stored as a screen ratio (0..1), never
  as absolute pixels, and the window is re-laid-out from `WindowMetrics` when the device folds or
  unfolds.
- **Dual-brain chat** — on-device `Qwen3-4B` GGUF through a llama.cpp JNI bridge, or any
  OpenAI-compatible `/chat/completions` endpoint with SSE token streaming.
- **Mode-scoped tool policy** — the cloud brain never even sees the device-control tool schemas;
  the local brain gets the full set. The policy is enforced a second time at execution time.
- **Encrypted API keys** — AES-256-GCM with a key held in the Android Keystore; only ciphertext
  is stored, and the settings screen shows a masked hint.
- **Voice in / voice out** — `SpeechRecognizer` for dictation, `TextToSpeech` for spoken replies.
- **Local conversation history** — SQLite (framework `SQLiteOpenHelper`), each assistant message
  tagged with which brain produced it.
- **Battery-aware** — animations stop on screen-off / pause, local inference runs with a small
  2048-token context and four threads, and generation is cancellable per token.

## Architecture

```
app/src/main/java/com/clio/petapp/
├── PetService.kt        foreground service + overlay window, drag, fold/unfold relayout
├── PetAssets.kt         animated WebP pet character (AnimatedImageDrawable, PNG fallback)
├── PetMode.kt           6 animation states (idle / connecting / working / …) + listeners
├── PetPrefs.kt          position ratio, size, character choice
├── MainActivity.kt      first-run permission flow (overlay → notifications → battery)
├── ChatActivity.kt      chat sheet: streaming, tool-call loop, TTS/STT, file & photo sending
├── SettingsActivity.kt  provider base URL / model / API key, context turns, mode switch
├── ProviderConfig.kt    provider definitions, fallback order, non-secret settings
├── ApiClient.kt         OpenAI-compatible streaming client (HttpURLConnection + org.json)
├── ModePolicy.kt        which tools each brain may see and execute
├── SecretStore.kt       Android Keystore AES-GCM secret storage
├── ChatDb.kt            local message history
└── LocalEngine.kt       llama.cpp JNI bridge: load / generate / cancel, single-flight guard
native/
└── llama_jni.cpp        the C++ side of LocalEngine (JNI entry points)
```

### Dual brain

| Mode | Brain | Where inference runs |
|---|---|---|
| `LOCAL` | `Qwen3-4B` GGUF via llama.cpp | fully on the phone, offline |
| `AUTO` | ordered fallback across cloud providers | network |
| `RAON` / `EXAONE` / `NVIDIA` | one fixed cloud provider | network |

`ApiClient` fails over to the next provider **only before the first token arrives**; once
streaming has started it finishes or errors out, so a reply is never duplicated. Default
endpoints (all editable in the settings screen, all OpenAI-compatible):

| Provider | Base URL | Default model |
|---|---|---|
| Raon (KRAFTON) | `https://raon-api.krafton.ai/v1` | `raon-1-mini` |
| EXAONE (LG) | `https://api.exaone.ai/v1` | `k-exaone_v2.5` |
| NVIDIA NIM | `https://integrate.api.nvidia.com/v1` | `nvidia/nemotron-3-ultra-550b-a55b` |

Bring your own key for whichever endpoint you use; keys are never shipped with the app.

### On-device engine

`LocalEngine` keeps one `llama_context` per process and answers the design constraints that
mattered on a phone:

- **single-flight generation** — a second concurrent `generate()` is rejected with
  `BusyException`, because two threads sharing a KV cache and batch is a native crash;
- **cooperative cancellation** — Kotlin drives the token loop (`nativeNext` per token), so
  closing the chat sheet stops generation on the next token instead of at the end;
- **unload is deferred** while a generation owns the engine (no use-after-free);
- **prompt budget is token-counted** and trimmed oldest-turn-first, keeping the system prompt;
- **load failures are classified** into typed exceptions instead of a silent `false`;
- `n_ctx 2048`, `n_batch 256`, `n_ubatch 128`, 4 threads — chosen for memory and thermals on a
  mobile SoC, not for throughput.

The JNI layer (`native/llama_jni.cpp`) is deliberately thin: init backend, load model from a
path, tokenize, evaluate a batch, sample, and free. Geometry is read back from the real context
instead of assumed, and a canary decode at load time proves the KV cache and graph are usable
before the first user prompt.

### Mode-scoped tool policy

`ModePolicy` implements two independent layers of defence against prompt injection:

1. **Schema isolation** — the tool list handed to the model is assembled per mode. A cloud model
   is never told that `read_sms`, `make_call` or `delete_file` exist.
2. **Execution-time check** — even if a tool name is invented or smuggled in through content,
   `executeTool()` re-checks `ModePolicy.allows()` before anything runs.

| Cloud-visible tools | Local-only tools |
|---|---|
| `web_search`, `save_note`, `ask_clio`, `save_to_pc` | `list_files`, `read_file`, `move_file`, `delete_file`, `open_camera`, `open_app`, `make_call`, `open_settings`, `read_sms` |

Destructive or externally visible actions (`delete_file`, `make_call`) ask the user for
confirmation in the UI before executing. SMS is readable **only** in local mode, where the
content never leaves the device — in cloud mode the tool does not exist at all.

### Tools

- `web_search` — routed by intent: weather via `wttr.in`, stock quotes via NAVER Finance +
  Yahoo Finance for the 5-day trend, otherwise DuckDuckGo instant answers and a Korean Wikipedia
  fallback (framework `HttpURLConnection` only).
- `save_note` / `save_to_pc` / `ask_clio` — optional PC bridge over HTTP on
  `http://localhost:8090` (`/ask`, `/result/{id}`, `/upload`). The bridge itself is **not**
  included in this repository; these tools degrade gracefully with a clear error message when
  nothing is listening.
- Device tools — file listing/reading/moving/deleting, camera, launching apps by name, placing a
  call, opening system settings pages, reading recent SMS.

### Security model

- API keys: generated AES-256-GCM key in `AndroidKeyStore`, ciphertext + IV stored in
  `SharedPreferences`, plaintext never logged, `••••abcd` masking in the UI.
- `network_security_config.xml` allows cleartext **only** for `localhost` (the optional PC
  bridge); everything else is TLS-only.
- The overlay window is `focusable=false` and `FLAG_NOT_TOUCH_MODAL`, so it cannot capture
  keystrokes meant for other apps.
- No analytics, no telemetry, no crash reporting SDK. Conversations stay in the app's SQLite file.

## Build

Requirements: JDK 17, Android Studio (or the Android SDK + NDK), Android Gradle Plugin 8.7.3,
Kotlin 2.0.21, Gradle 8.9 (wrapper included). `minSdk 26`, `targetSdk 34`, `compileSdk 34`.

```bash
cd android
./gradlew assembleDebug
```

The project builds without any AndroidX or third-party dependency, but the **native library is
not included** in this repository (binary artifacts and model files are intentionally excluded).
You need to provide `libclio_llama.so` yourself:

1. Install the Android NDK (r26+ recommended) and clone llama.cpp.
2. Build it as a static library for `arm64-v8a`, then compile `native/llama_jni.cpp` against it
   into a shared library named `libclio_llama.so`:
   ```bash
   $ANDROID_NDK/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android26-clang++ \
     -shared -fPIC -O2 -std=c++17 \
     -I<path-to-llama.cpp>/include -I<path-to-llama.cpp>/ggml/include \
     native/llama_jni.cpp libllama.a libggml*.a \
     -llog -landroid -o android/app/src/main/jniLibs/arm64-v8a/libclio_llama.so
   ```
   The bridge uses the `llama_batch_ext_*` helper family (`_init`, `_clear`, `_add_token`,
   `_set_pos`, `_set_output_logits`, `_free`) plus `llama_vocab`, i.e. a llama.cpp revision that
   provides that thin batch wrapper. If your checkout names these differently, adjust the calls
   in `native/llama_jni.cpp` — the Kotlin side only needs `System.loadLibrary("clio_llama")`.
3. Drop your GGUF model (e.g. a Qwen3-4B quantisation) onto the device and select it in the app:
   *API 설정 → 로컬 모델* picks the file and copies it into the app's internal storage. The
   path is remembered in `ProviderConfig`.

`local.properties`, keystores and `*.gguf` are git-ignored; set your own release signing config
before shipping an APK.

### Permissions

| Permission | Why |
|---|---|
| `SYSTEM_ALERT_WINDOW` | draw the pet above other apps |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | keep the overlay alive |
| `POST_NOTIFICATIONS` | the required foreground-service notification |
| `INTERNET`, `ACCESS_NETWORK_STATE` | cloud inference and network tools |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | avoid the OS killing the pet |
| `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*` | file tools (needs the special "All files access" grant) |
| `CALL_PHONE`, `RECORD_AUDIO` | `make_call`, voice input |
| `READ_SMS` | `read_sms`, local mode only |

## Grok Integration Roadmap

The transport layer was written against the OpenAI chat-completions shape, so xAI's API is a
configuration change rather than a rewrite.

- **Grok API as the cloud brain.** `ProviderConfig` holds `(baseUrl, model)` pairs and
  `ApiClient` speaks plain `/chat/completions` with SSE deltas and `tools`. Adding
  `https://api.x.ai/v1` with a Grok model gives the pet a fast reasoning fallback for the cases
  where 4B-on-device is not enough, while keeping the same fallback, cancellation and
  tool-calling code paths. Because `ModePolicy` already separates cloud from device tools, a
  Grok-backed cloud brain inherits the restricted tool set automatically.
- **Grok Voice / Imagine for presence.** Today voice is `SpeechRecognizer` + `TextToSpeech`,
  which is turn-based. A real-time voice session (streaming audio up, streamed speech back)
  would let the pet hold a conversation instead of answering prompts; the pet state machine
  (`PetMode`) is where "listening" and "speaking" states would slot in. On the visual side,
  generated animation loops would extend the bundled WebP character with new states
  instead of hand-authored sprite work.
- **Grok Build to harden the runtime.** The two areas where the prototype still spends its
  engineering time are (a) native stability — `LocalEngine` currently keeps llama.cpp in the
  app process, and moving inference into an isolated `:local_llm` process would turn a native
  crash into a recoverable disconnect — and (b) tool-call reliability on small models, where the
  local prompt format (`<tool_call>{...}</tool_call>`) is parsed leniently and needs a stricter,
  model-agnostic contract.

## Status and limitations

- Prototype quality: it runs on a real device, but there are **no unit or instrumentation
  tests** in this snapshot and no CI.
- The in-app UI strings are Korean (`res/values/strings.xml` is a single locale); the code and
  this README are English.
- `MANAGE_EXTERNAL_STORAGE` means a store release would need a declared exemption; this is a
  personal-assistant app, not a Play-Store-ready product.
- Only `arm64-v8a` was targeted for the native library.
- The PC bridge used by `ask_clio` / `save_to_pc` is out of scope of this repository.

## Sanitization

Before publication the snapshot was scrubbed and the result re-scanned with a regular-expression
sweep covering: personal names and handles, family names, school and district names, private
network addresses (a Tailscale `100.x` host and a localhost bridge), Windows absolute paths and
keystore locations, e-mail addresses, phone numbers and API-key prefixes (`sk-`, `ghp_`, `AIza`,
`xoxb-`, `xapp-`). The sweeps over text and over printable strings in binary assets return zero
hits. The following were also removed: the app's pinned debug keystore configuration, the
prebuilt `libclio_llama.so`, model files, the design/issue documents that accompanied the
prototype, and screenshots of the device. Image assets carry no EXIF/text metadata.

Character art is a single custom 3D-rendered bunny-eared girl: `res/raw/clio_pet_3d.webp`
(120-frame transparent animation), `drawable-nodpi/pet_char_3d.png` (static fallback) and
`drawable-nodpi/pet_char_3d_avatar.png` (circular portrait used for the launcher icon and the
per-state avatar). The earlier photographic character frames were removed from the repository
and from its history for likeness and copyright reasons; no photographic person remains in any
asset.

## License

No license has been chosen yet, so all rights are reserved by the author. If you would like to
reuse or contribute, please open an issue to discuss it.
