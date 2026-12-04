# Android AI Assistant — Project Plan

> Replace Google Assistant / Gemini on Android with an offline-first assistant. Personal daily driver first; possibly OSS later.
> Last updated: 2026-10-12 (Phase 2 + Phase 3 delivered — see §12 and §13)

---

## 1. Goal

An Android assistant that:
- Handles everyday assistant tasks: alarms, timers, WhatsApp + SMS messages, calls, navigation, music, open app, torch, volume, read notifications, "what's on my screen".
- Works **fully offline by default** with a small local model.
- Escalates to an optional cloud brain (Gemini API) only for hard queries, user-toggled.

## 2. Verified environment

| Item | Value |
|---|---|
| Android SDK | **`/home/muneeb/android`** (NOT `~/Android/Sdk`) |
| `ANDROID_HOME` / `ANDROID_SDK_ROOT` | `/home/muneeb/android` ✓ |
| `sdkmanager` / `avdmanager` | on PATH ✓, `~/android/platforms` exists ✓ |
| JDK | OpenJDK 17.0.20.1 ✓ |
| `adb` | on PATH ✓ (no device connected at time of writing) |
| Gradle | none yet (`~/.gradle` absent) |
| Android Studio | **not installed** — CLI builds only, fine |
| Machine | 31GB RAM, 86GB free disk |
| Target device | **Pixel 8, Tensor G3, Android 17 / API 37**, uid `u0_a307` (personal driver; no OEM matrix). The ROM is a Pixel OS / GrapheneOS-family mix — §13's NPU findings are specific to it, in particular that `/vendor/lib64/libedgetpu_litert.so` is absent from its `public.libraries.txt`. |
| Locale | **English only at launch** |

No SDK setup work required — Phase 0's blocker was a false alarm.

## 3. Architectural decisions

| # | Decision | Rationale |
|---|---|---|
| 1 | **Full system assistant** — `VoiceInteractionService` + `ROLE_ASSISTANT` | Gets the gesture, system UI, `AssistStructure` screen context, and automatic SMS/call-log access. Not an overlay or share-sheet. |
| 2 | **Hybrid offline-first** | Offline always by default; cloud brain opt-in for hard queries. |
| 3 | **~1GB local model budget** | 870MB total lands inside it. |
| 4 | **WhatsApp**: `whatsapp://send` prefill + **opt-in AccessibilityService auto-send** | No public send API exists. Auto-send needs in-app disclosure + side-load (Play policy wall avoided). |
| 5 | **Side-load APK** | Play Store AccessibilityService declaration is **out of scope** during dev. |
| 6 | **Pixel / GrapheneOS only** | DSP hotword path is blocked anyway (never grantable to a side-loaded app); **offline SpeechRecognizer does NOT exist on this device — GrapheneOS ships no recognizer**, so Vosk is mandatory (pulled forward from Phase 4). No OEM fragmentation because there is exactly one target device. |
| 7 | **English only** | Simplifies router, golden tests, model choice. Language added later by adding fixtures — the pure-JVM NLU module makes that cheap. |
| 8 | **DSP custom keyphrase: ruled out** | See §7. |

## 4. Architecture — the tiered cascade

The core insight: **route cheaply first, escalate rarely.**

```
utterance
   │
   ▼
┌─ Tier 0 ──────────────────────────────────────────┐
│ Regex / grammar router · no ML · <50ms · ~0MB     │  → ~70% of commands
└───────────────────────────────────────────────────┘
   │ low confidence
   ▼
┌─ Tier 1 ──────────────────────────────────────────┐
│ FunctionGemma 270M INT8 · .litertlm · 288MB       │  → tool calling, 85% acc on mobile actions
└───────────────────────────────────────────────────┘
   │ not a tool call
   ▼
┌─ Tier 2 ──────────────────────────────────────────┐
│ Gemma-3-1B-IT · .litertlm · ~600MB                │  → chat / fallback
└───────────────────────────────────────────────────┘
   │ (only if user opts in)
   ▼
┌─ Tier 3 ──────────────────────────────────────────┐
│ Gemini API                                        │  → hard queries
└───────────────────────────────────────────────────┘
```

**Why the tier order matters:** big models stay *unloaded* until needed, so RAM and battery stay low and the app is useful before any download finishes. Tier 0 is a speed/RAM optimisation, not damage control — see §7 for why it can't be skipped (context cost).

## 5. Module structure

```
:app
:core:model            // shared types: Utterance, ResolvedIntent, ToolCall, ToolResult
:core:common           // result types, dispatchers, clock, text normalisation
:core:designsystem     // Compose theme, components
:service:voiceinteraction  // VoiceInteractionService, Session, AssistantActivity
:service:wakeword          // HotwordDetectionService + SoftwareHotwordDetector
:service:audio             // mic capture, TTS chimes, AudioFocus
:service:llm               // LiteRT-LM engine, model download/cache, cascade driver
:data:intent            // ★ PURE JVM — router, slot classifier, tool registry
:data:tools               // Android tool implementations (ACTION_SET_ALARM, etc.)
:data:accessibility       // opt-in AccessibilityService for WhatsApp auto-send
:data:prefs               // DataStore settings
```

**The critical rule: `:data:intent` and `:core:model` have zero `android.*` imports.**
All NLU is developed against fast pure-JVM golden tests — milliseconds per run — instead of `adb install` loops. This is what makes Phase 1 cheap, and it's the single highest-leverage decision in the build plan.

## 6. Tech stack

### Core
| Concern | Choice | Note |
|---|---|---|
| Language | **Kotlin 2.x** | LiteRT-LM's Kotlin API is the one that's stable |
| UI | **Jetpack Compose + Material 3** | `VoiceInteractionSession` view via `ComposeView` |
| Build | **Gradle, Kotlin DSL + version catalog** (`libs.versions.toml`) | wrapper-managed; no global Gradle/Kotlin needed |
| minSdk / targetSdk | **33 / 37** | SoftwareHotwordDetector needs target 34+; raised to 37 for Compose 1.12.1 (§12.2) |
| JVM target | 17 | matches installed JDK; note the litertlm classes.jar is class-file 65 (§13.4) |

### Architecture
Clean-arch layering · **Hilt** DI · **Coroutines + Flow** everywhere · MVVM for settings/onboarding, a state-machine pipeline for command handling.

### Libraries
| Concern | Choice |
|---|---|
| Local LLM | `com.google.ai.edge.litertlm:litertlm-android` (CPU / GPU / **NPU**) |
| ASR (primary) | `android.speech.SpeechRecognizer` + `EXTRA_PREFER_OFFLINE` |
| ASR (own recognizer) | implement a `RecognitionService` in the VIA |
| ASR (hard-offline) | Vosk or sherpa-onnx — Phase 4 decision |
| TTS | `android.speech.tts.TextToSpeech` (neural + offline voices) |
| Wake word | **sherpa-onnx** KWS, or microWakeWord — validates in Phase 5 |
| Model download | OkHttp + `work-runtime-ktx` (resumable, checksum-verified) |
| Serialisation | `kotlinx.serialization` (works in pure-JVM modules) |
| DI | Hilt |
| Logging | Timber |
| DB (Phase 4+) | Room — command history |
| Testing | JUnit 4 + kotlin-test + Turbine + MockK/Truth |

### Deliberately **not** using
- **Flutter/Dart** — you have it installed, but `VoiceInteractionService`, `ROLE_ASSISTANT`, `AssistStructure`, `HotwordDetectionService` have no Flutter equivalents; you'd fight platform channels the whole build.
- **Rust** — installed, but TFLite/LiteRT already ship JNI bindings. A Rust KWS adds a whole toolchain for zero gain here.
- **MediaPipe LLM Inference API** — deprecated / maintenance-only. **LiteRT-LM is the successor.**
- **Whisper** — whisper-tiny on a Pixel 6a averaged **40.8s per utterance**. Unusable for realtime.
- **Ollama** — desktop/server runtime, not Android.
- **Kotlin Multiplatform** — plain pure-JVM modules get the same fast tests without the infra cost today. The module boundaries are KMP-shaped if an iOS port ever matters (LiteRT-LM supports iOS too), but no KMP infrastructure yet.

## 7. Hard-won technical findings

### Wake word
- **DSP custom keyphrase is impossible for a side-loaded app.** `KeyphraseEnrollmentInfo` skips any app without `FLAG_PRIVILEGED`, and requires the app to hold `MANAGE_VOICE_KEYPHRASES` — a `signature|privileged` permission already whitelisted to `com.google.android.hotwordenrollment.xgoogle` in `/system/etc/permissions/privapp-permissions-google.xml`.
- **Priv-app route**: possible only with an unlocked bootloader + Magisk (AVB/dm-verity blocks `/etc/permissions` edits; `ro.control_privapp_permissions=enforce` is default). Even then, `updateKeyphraseSoundModel()` needs a `KeyphraseSoundModel` in Tensor G3's SoundTrigger HAL format, for which **no public training path exists**. Not worth chasing.
- **Shizuku is not a privilege escalation** — it relays your API calls as the shell user; your app's identity never changes. Cannot grant `signature`-level permissions, dies on reboot.
- **The correct path is `SoftwareHotwordDetector` + `HotwordDetectionService`** (AOSP):
  > *"Apps targeting `UPSIDE_DOWN_CAKE` and above... can create a single `SoftwareHotwordDetector` in parallel with any other active `AlwaysOnHotwordDetector` instances."*
  > *"the system streams audio from the device microphone to this application's `HotwordDetectionService`"*
  - `DETECTOR_TYPE_TRUSTED_HOTWORD_SOFTWARE` — system-trusted, no mic contention.
  - Requires: `android.voice_interaction` metadata with `android:hotwordDetectionService`; that service `android:isolatedProcess="true"` + `BIND_HOTWORD_DETECTION_SERVICE`; `RECORD_AUDIO`.
  - **Risk**: parts sit near the `@hide`/`@SystemApi` line → empirical verification on the Pixel 8 required in Phase 5.
  - **Cost**: AOSP explicitly warns *"There is a noticeable impact on battery while recognition is active."*

### FunctionGemma 270M — official on-device benchmarks
S25 Ultra, CPU, LiteRT XNNPACK delegate, 4 threads, 512 prefill / 32 decode tokens:

| Backend | Quant | Context | Prefill tok/s | Decode tok/s | TTFT | Size | Peak RSS |
|---|---|---|---|---|---|---|---|
| CPU | dynamic_int8 | 1024 | **1718** | **125.9** | **0.3 s** | 288 MB | 551 MB |
| CPU | dynamic_int8 | 1024 | **1743** | **125.7** | **0.3 s** | 288 MB | 549 MB |

- Accuracy: base FunctionGemma **58%** on Mobile Actions → mobile-actions fine-tune **85%**.
- Pre-converted `.litertlm` exists (`litert-community/functiongemma-270m-ft-mobile-actions`, `Yagna1/functiongemma-270m-mobile-actions` — 271–288MB INT8, 1024-token KV cache, one-line HF download).
- The published `~13s per function-call turn` figure is **an outlier, not a planning number** — it came from a 15-category fine-tune with a much larger schema, run in a Buildozer/Kivy/PyJNIus harness with "informal prompt trials". Real cost is **~1s of model time**, matching the observed 2–5s end-to-end.

### ⚠ The dominant cost driver: prefill length
TTFT above assumes **512 prefill tokens**. Tool schemas run 80–150 tokens each, so 40 tools ≈ 3,000–6,000 tokens.

| Prefill tokens | S25 Ultra (1718 t/s) | Pixel 8 Tensor G3 (est. 2–3× slower) |
|---|---|---|
| 512 | 0.3 s | 0.6–0.9 s |
| 1,500 | 0.9 s | 1.8–2.7 s |
| 4,000 | 2.3 s | 4.6–6.9 s |

**Consequence: tool-schema subsetting is a first-class Phase 3 requirement.** Group tools by intent, pass only the ~5–10 relevant to the request.
Secondary constraint: the pre-built model has a **1024-token KV cache**, and LiteRT has a known bug where `max_num_tokens > 4096` crashes on mobile — long-context `.litertlm` is fragile.

### Acceleration
Research note: *"NPUs dominated prefill (>1,400 tokens/s), while CPUs/GPUs were faster in decode."* NPU (available for Gemma from LiteRT-LM v0.7) attacks TTFT; CPU is still better for decode. Measure both on the Pixel 8.

### Other
- **MediaPipe LLM Inference API**: deprecated. LiteRT-LM is the successor (Kotlin-stable, CPU/GPU/NPU, native tool calling, Gemma/Llama/Phi-4/Qwen).
- **Gemma-4-E2B** (~2.58GB) is LiteRT-LM's flagship but over budget. Best-in-class tool callers (Qwen3-4B, Phi-4-Mini, Gemma-4-E4B) are 2–4GB — also out.
- **Alarms**: `ACTION_SET_ALARM` / `ACTION_SET_TIMER` — exact, **no permission**, dodges the `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` Play-policy wall.
- **Calls**: `ACTION_DIAL`. **SMS**: `SmsManager` (ROLE_ASSISTANT grants access). **Nav**: `google.navigation:`.
- **WhatsApp**: **only** `whatsapp://` prefill — no public send API.
- **Whisper**: 40.8s/utterance on Pixel 6a — excluded.
- **Play AccessibilityService policy**: prominent in-app disclosure + approved Permissions Declaration Form, and must **not** set `isAccessibilityTool`. Side-loading avoids this during dev; build the disclosure anyway.

## 8. Phase plan

| Phase | Weeks | Outcome | Gate |
|---|---|---|---|
| **0. Foundations** | 1 | Gradle skeleton, module graph, first APK on the Pixel 8 | app launches on device |
| **1. The brain (device-free)** | 1–3 | `:data:intent` — router, slot classifier, tool registry + **300-utterance golden suite** | green in seconds, no device |
| **2. Assistant identity** | 3–4 | `VoiceInteractionService`, session process, `ROLE_ASSISTANT` flow, first end-to-end gesture→action | gesture fires assistant |
| **3. Offline LLM** | 4–6 | LiteRT-LM, model download/cache, cascade, **benchmark harness (CPU/NPU/GPU)**, **tool-schema subsetting** | measured latency budget met |
| **4. Daily-driver breadth** | 6–9 | Full tool catalog, capability onboarding, WhatsApp prefill + opt-in auto-send, offline TTS | all daily routines work |
| **5. Always-on wake word** | 9–10 | `HotwordDetectionService` + `SoftwareHotwordDetector`, enroll + tune KWS, battery profile | battery cost acceptable |
| **6. Hardening / release** | 10–12 | Cold start, memory, reliability, release APK | stable for daily use |

**Order is deliberate:** Phase 1 before Phase 2 because the NLU layer determines whether the app feels like Google Assistant or a toy, and it's the fastest thing to iterate (pure-JVM golden tests, no device). Models land in Phase 3, not Phase 0, because the cascade means the app is useful *before* any 288MB download exists.

## 9. Risks and open questions

| Risk | Status |
|---|---|
| `SoftwareHotwordDetector` works on Pixel 8 / Android 16 | **Unverified — test first in Phase 5.** Parts are `@hide`/`@SystemApi`-adjacent. |
| FunctionGemma latency on **Pixel 8** (not S25) | **Unverified — benchmark in Phase 3.** All published numbers are Snapdragon or Tensor G3 CPU. |
| Tool-schema subsetting keeping prefill short enough | Design item, Phase 3 |
| Battery cost of software hotword | Profile in Phase 5; explicitly flagged by AOSP |
| LiteRT-LM API churn | Mitigate: wrap behind our own `LlmEngine` interface |
| Long-context `.litertlm` crashes (`max_num_tokens > 4096`) | Known LiteRT bug — keep context tight |
| `AssistStructure` availability not guaranteed | Always have a non-context fallback path |
| Play AccessibilityService declaration | **Out of scope — side-loading** |
| No device connected yet | Connect before Phase 2 |
| Play Integrity / banking apps | Only affected if we ever root; not planned |

## 10. Open design questions to resolve during build

1. **Wake-word KWS model & runtime** — sherpa-onnx vs microWakeWord vs Porcupine (licence). Decide in Phase 5.
2. **ASR hard-offline fallback** — Vosk vs sherpa-onnx vs repurposing the on-device recognizer. Phase 4.
3. **Intent → tool-group mapping for subsetting** — what taxonomy best keeps prefill under ~1,500 tokens? Phase 3.
4. **Gemma-3-1B-IT still needed?** FunctionGemma at 85% may cover tool calls; Tier 2 may become optional. Phase 3 evidence decides.
5. **Contact-name resolution** — needs Contacts permission + fuzzy matching against a local index.

---

## 12. Build log — actuals vs. plan

### 12.1 Phase 1 (delivered, 167 tests green)
`:core:model`, `:core:common`, `:data:intent` all compile as pure JVM. 22 tools, ~60 routing rules,
4 test files (`NormalizedTextTest` 8, `TimeParserTest` 27, `DurationParserTest` 17, `CatalogTest` 11,
`RouterGoldenTest` 104). The golden suite found **9 real product bugs**, most valuable of which:
- `IndexOutOfBoundsException` on `toggleRules`/`device/torch-enable` (regex had no capture group the extractor read).
- DurationParser's compact `1h30` form ate TimeParser's `19h45` clock form → wrong alarm.
- `NormalizedText` turns `:` into a separator, so **every colon regex in TimeParser was dead code** — "7:30pm" never parsed correctly.
- `labelIn` stripped word *prefixes* ("tomorrow" → label "morrow") not leader words.
- Noon/midnight skipped the future-roll; explicit past times stayed in the past.
- `RoutingRule.confidence` was a dead field nobody read — removed so confidence has exactly one home.

**Behaviour change from the plan (user-approved):** `preferAm` now applies only to `alarm/wake-up`;
`alarm/verb` and `alarm/noun` use soonest-future, so "set an alarm for 3" at 14:00 means 3pm.
Explicit am/pm/"in the morning" still always wins and rolls to tomorrow if past.

### 12.2 Phase 2 (delivered, APK buildable, **not runtime-verified**)
All 7 modules compile. `app/build/outputs/apk/debug/app-debug.apk` ≈ 60MB.

**Deviation from plan — DI is manual, not Hilt.** `AssistantRuntime` is a process-wide object
installed from `AssistantApplication.onCreate()`. Reason: Hilt on this build needs KSP, and `kapt` is
**incompatible with AGP 9 built-in Kotlin** — so Hilt costs a whole annotation-processing toolchain
for two dependencies. Revisit when Phase 3/4 gives the graph real weight. Works because every process
of an app runs `Application.onCreate`.

**Deviation from plan — the session hands off to an Activity instead of drawing its own window.**
`AssistantSession.onHandleAssist`/`onShow` call `startAssistantActivity(...)` then `hide()`. A
`VoiceInteractionSession` Window is a hostile place to put a UI: no activity lifecycle, no easy
runtime-permission prompt, and the keyboard doesn't cooperate. `AssistantActivity` gets all of that
for free. `launchedThisActivation` guards the double-launch because both callbacks fire per gesture.

**Deviation from plan — `recognitionService` metadata omitted.** Declaring our own `RecognitionService`
in the VIA metadata requires the user to also pick us as the recognizer in system settings before
`SpeechRecognizer` works. Phase 2 uses the device recognizer with `EXTRA_PREFER_OFFLINE` instead.

**Deviation from plan — compileSdk 37, not 36.** Compose 1.12.1 (BOM 2026.09.00) requires compileSdk 37+.
`targetSdk` stays 36 and `minSdk` 33 per the plan — compileSdk is only the "what may I reference" knob.

**Build infrastructure gotchas worth remembering:**
- **AGP 9.0+ has built-in Kotlin enabled by default.** Android modules must NOT apply
  `org.jetbrains.kotlin.android`; it hard-fails. Android modules configure JVM target via a
  `kotlin { compilerOptions { jvmTarget } }` block. Root `subprojects` block guards Kotlin config behind
  `plugins.withId("org.jetbrains.kotlin.jvm")`.
- `BuildConfig.DEBUG` is off by default in AGP 9 and deprecated to re-enable. Use
  `(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0`.
- `#` is not a Kotlin comment in `.kts` files — use `//`.
- `android:Theme.DeviceDefault.DayNight.NoActionBar` does not exist. Use `Theme.DeviceDefault.DayNight`
  + `windowActionBar=false` + `windowNoTitle=true`.
- `Timber.DebugTree` is `Timber.DebugTree`, nested — there is no top-level `timber.log.DebugTree`.
- Platform override nullability is not inferable from javap's Java signatures. `onHandleAssist(state)`
  is non-null; `onHandleAssistSecondary(...)`, `onShow(data, flags)` are nullable. The Kotlin
  "overrides nothing" error prints the expected signature — read it instead of guessing.
- Kotlin framework packages: `android.service.voice.VoiceInteractionSession`, NOT
  `android.voiceinteraction.*` (that package does not exist; javap fails).
- `platforms;android-37` is not a package name. Android now ships minor-version platforms
  (`platforms;android-37.0`, `37.1`, `37.2`).
- `viewModelScope` needs `lifecycle-viewmodel-ktx`, which is NOT pulled in by `lifecycle-runtime-ktx`.
- `material3` no longer pulls Compose icons transitively, and `Mic`/`MicOff` are not even in
  `material-icons-core` — `material-icons-extended` is required (≈5MB of the APK).

**Runtime verification status (updated 2026-10-12):** the gesture→`AssistantActivity` path and
`RoleManager` role-request flow were **verified on device** — `ROLE_ASSISTANT` is granted and the
assist gesture opens the app. `SpeechRecognizer` offline recognition is still compile-verified only.
The device has since been disconnected.

### 12.3 What Phase 2 built
| Module | Contents |
|---|---|
| `:core:designsystem` | `AssistantTheme` + 18sp body type (read aloud at arm's length) |
| `:data:tools` | `ToolExecutor`/`ToolOutcome` + `IntentToolExecutor`: 3 shapes of tool — **Delegate** (alarm/timer/call/nav/SMS/WhatsApp — no public API exists, only an intent), **Local** (torch, media pause, clock/battery answers), **Deferred-to-Phase-4** (wifi/bluetooth/airplane/DND/volume/brightness open the matching Settings.Panel because writing `Settings.Secure` needs a system app; real toggling is the opt-in AccessibilityService) |
| `:service:voiceinteraction` | `AssistantVoiceInteractionService`, `AssistantSessionService`, `AssistantSession`, `AssistantActivity`, `CommandPipeline`, `SpeechInput` (one reused `SpeechRecognizer`, `EXTRA_PREFER_OFFLINE`, destroys+builds fresh on error), `SpeechOutput` (TTS), `AssistantSessionViewModel`, `AssistantSessionScreen`, `AssistantRuntime`/`AssistantState` |
| `:app` | `AssistantApplication`, `MainActivity` (ROLE_ASSISTANT request flow + re-queries `isRoleHeld`), `MainViewModel` + `MainScreen` (role card, typed-command playground showing rule/confidence/slot trace, engine card), `AndroidClock` |

Typed input and spoken input both go through the **same** `CommandPipeline.handle`, and every exchange
records `ruleId` + confidence + slot names, so a wrong command is diagnosable from the UI alone — this
replaces `adb logcat` for the common case.

`CommandPipeline` was built as the seam for Phase 3, and this seam is now **occupied**: `Tier1Handler`
is a third constructor argument and the caller signature (`one utterance in, one CommandResult out`)
still has not changed. See §13 for what firing it revealed.

---

## 13. Phase 3 — VERIFIED on device (Pixel 8 / Tensor G3 / Android 17 API 37)

Everything in this section was measured on `38291FDJH008YC`, not inferred. The device is now
disconnected, so treat the numbers as a benchmark to re-confirm rather than a permanent property.

### 13.1 The cascade is live end-to-end

`AssistantApplication.onCreate` → `findModel()` → `LlmEngines.forTier1(...)` →
`AssistantRuntime.installTier1(...)` → `CommandPipeline(tier1 = ...)`. Verified logcat:

```
I AssistantApplication: Tier 1: installed over mobile-actions_q8_ekv1024.litertlm (271 MiB)
I CommandPipeline: Tier 1 called message.sms with [body, recipient] for domains [MESSAGE]
```

Launcher UI showed `rule tier1/function-calling · 50% · body, recipient` and the SMS tool
actually executed with the model's parsed arguments. **A wrong utterance reaching Tier 1 degrades
to Tier 0, which is safe.**

### 13.2 Measured (FunctionGemma 270M, q8, ekv1024, prefill=128 decode=32)

| Backend | init | prefill | decode | TTFT |
|---|---|---|---|---|
| **CPU-4thread** | **1.94 s** | **313 tok/s** | **40.8 tok/s** | **0.43 s** |
| CPU-8thread | — | 258 tok/s | 40.4 tok/s | — |

**More threads is slower at this model size.** CPU-4-threads is therefore deliberately
`LlmEngines.TIER1_THREADS`, not `Runtime.availableProcessors()`.

The 1024-token KV cache makes **tool-schema subsetting a hard requirement, not an optimisation**:
`Tier1Handler.DEFAULT_MAX_TOOLS = 6`, giving ~3 s per 6-tool turn — inside the 2–5 s budget.

### 13.3 NPU: five bugs fixed, one vendor wall remains

The Tensor G3 Gemma3-1B bundle (`Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm`, 874,631,968 B)
was built from an ungated community repo, not Google. Getting it to *try* the NPU required:

1. Rebuilding `liblitertlm_jni.so` from LiteRT-LM v0.18.0 (the shipped AAR has no backend 5).
2. Building `libLiteRtDispatch_GoogleTensor.so`.
3. **Shipping `libedgetpu_litert.so` (6,399,408 B, from `/vendor/lib64/`) in the app's own
   jniLibs.** This was the real fix: `sb_api_late_binding.cc` `dlopen`s the bare soname
   `"libedgetpu_litert.so"` and resolves it through `public.libraries.txt` — which this ROM does
   not list it in, so an app's `dlopen` fails by linker-namespace policy (not SELinux, not
   permissions; the file is readable). Shipping it in jniLibs makes the app namespace resolve it.
4. Flipping one `# copybara:uncomment` line in LiteRT's google_tensor dispatch BUILD.

That eliminated five distinct error logs (`Failed to initialize SB`, `Unsupported dispatch runtime
version`, `Failed to get buffer requirements for tensor kv_cache_*` ×26 layers,
`Node number 1 (DELEGATE) failed to prepare`, `Failed to allocate tensors`) and got the chain as
far as `NPU accelerator registered` → delegate hooks → `Found async dispatch capabilities`.

**The wall:** `thrInvocationContextGet` returns nullptr →
`"Failed to get SB invocation context"` (`litert_dispatch_invocation_context.cc:121`), reached
only *after* graph creation succeeds. This is inside the vendor DarwiNN library, with no
source-level lever. The model card is honest about the same limit (G6 fails a warmup RET_CHECK;
G3 is "awaiting a Pixel 8 report").

**And it doesn't matter.** The model card's own G4 measurement is ~16 tok/s decode (prefill-bound
by design), versus FunctionGemma's 40.8 tok/s on this device's CPU. For a tiered cascade of short
utterances and tool calls, **CPU is the correct Tier 1 backend regardless of the NPU working**.

### 13.4 Bugs found by adding diagnostics

The Timber line in `CommandPipeline.escalate()` is what exposed all of these:

1. `findModel()` guessed by file size → could silently load the wrong model.
2. The Model UI row displayed benchmark output with a "none loaded" fallback.
3. `Escalated` promised "Tier 1 arrives in Phase 3" after Tier 1 had shipped.
4. **`engine.initialize()` was never called** — `Engine(EngineConfig(...))` is a lazy shell, so
   Tier 1 could never have fired. (`isReady` also deadlocked on `conversation?.isAlive`; it now
   reads `engine.isInitialized()`, which requires the empty-parens form for a Java boolean
   accessor.)
5. `tool(OpenApiTool)` takes **one** tool per provider and parses `.getToolDescriptionJsonString()`
   as a JSON **object** — an array crashes the process.
6. Test JVM is 17; the patched litertlm classes.jar is class-file 65.0 → `UnsupportedClassVersionError`.
   Fixed by extracting pure `object ToolSchemas` / `object ArgMapper`.

### 13.5 `:app` must never import LiteRT-LM

`service/llm/build.gradle.kts` declares the library as `implementation`, so it cannot leak to a
consumer's compile classpath. That is deliberate and matches `LlmEngine.kt`'s KDoc. `LlmEngines` is
the factory that both satisfies the compiler and keeps the backend choice (plus its evidence)
inside `:service:llm` where it belongs.

---

## 14. Phase 3 continued — voice cascade closed + the last wiring gap (Pixel 8, 2026-10-12)

### 14.1 Speech recognition is real on this ROM (earlier assumption was wrong)
`adb shell pm query-services -a android.speech.RecognitionService` →
`com.google.android.apps.miphone.aiai.app.AiAiSpeechRecognitionService` — Android System
Intelligence's **SODA offline recognizer**. A package-name grep only finds
`com.google.android.apps.accessibility.voiceaccess`, which is the accessibility gesture
service, *not* a recognizer. Probe by intent-filter, never by package name.

Verified chain: gesture (`adb shell input keyevent 219`, `KEYCODE_ASSIST`) →
`I Session: onHandleAssist — gesture reached the assistant` → `D SpeechIn: ready for speech` →
`I RecognizerDelegation: delegating ASR to com.google.android.as/…AiAiSpeechRecognitionService` →
`D SpeechIn: end of speech` → router → `D IntentToolExecutor: exec media.play {}`.

### 14.2 ⭐ The bug only a live device finds — a `null` default at a construction site
`AssistantSessionViewModel.kt` built the **voice** cascade with two arguments:
```kotlin
private val pipeline = CommandPipeline(AssistantRuntime.resolver, AssistantRuntime.executor)
```
`CommandPipeline`'s third parameter is `tier1: Tier1Handler? = null`. The **typed** playground
(`MainViewModel.kt:62`) passed `AssistantRuntime.tier1`; the voice session did not. So the
omission compiled clean, warned about nothing, and silently degraded every spoken escalation
to `Escalated`:
```
10-12 13:20:58.419 D CommandPipeline: Tier 1 not installed; escalating Ask Mom what time she's coming over
```
— in a process that had logged `Tier 1: installed over mobile-actions_q8_ekv1024.litertlm`
nine minutes earlier. **198 green tests and a green build could not see it**, which is the
lesson: a green suite says nothing about arguments that were never passed.

Fix: pass `AssistantRuntime.tier1` (it is read at ViewModel-construction time, after
`Application.onCreate` → `installTier1()`, so it resolves). Verified on the Pixel 8 with two
spoken turns:
```
I tflite : Replacing 1625 out of 1677 node(s) with delegate (TfLiteXNNPackDelegate)
I CommandPipeline: Tier 1 called query.time with [] for domains [QUERY]
D IntentToolExecutor: exec query.time {}
```

### 14.3 The regression test that would have caught it
`service/voiceinteraction/src/test/kotlin/com/assistant/voiceinteraction/ui/AssistantSessionViewModelTest.kt`
(Robolectric 4.16, `@Config(sdk = [34])`, `@LooperMode(PAUSED)`). Two tests:
`spoken escalation reaches the tier 1 model` (a Tier-0-declining utterance must reach the
model — asserts `engine.calls == 1`) and `spoken utterance the router answers never consults
the model`. **Verified by mutation**: reverting the one-line fix makes exactly this test fail
(`9 tests completed, 1 failed`); restoring it makes the suite green again.

Wiring needed: `testImplementation(libs.robolectric)` + `libs.androidx.test.core` and
`testOptions { unitTests.isIncludeAndroidResources = true }` on `:service:voiceinteraction`.
Traps: `:app`-only types (`AndroidClock`) are invisible from this module — use
`com.assistant.common.Clock` (`:core:common`, re-exported via `api`) with `Clock.fixed(...)`,
which is a companion helper and compiles fine.
`Shadows.shadowOf(Looper.getMainLooper()).idle()` + `Robolectric.flushForegroundThreadScheduler()`
is what actually lets `viewModelScope.launch` run to completion.

### 14.4 Test total
**200 tests, 0 failures, 11 suites** (198 before + 2 new Robolectric tests on
`:service:voiceinteraction`, which previously had no Robolectric).

---

## 15. Model catalog honesty (2026-10-12)

The device's staged Gemma bundle was hashed from the phone itself:

```
$ adb shell "run-as com.assistant sha256sum files/models/Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm"
43f1b935cc24fb2e636f3ef910ad02ee838cebe2393900da3d2a629ffd091c3e
```

It matches the value carried in notes for months, so the file is authentic. What it also exposed is that two
different Gemma 3 1B artifacts are being conflated:

| | On disk | In `ModelCatalog.GEMMA_3_1B` |
|---|---|---|
| File | `Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm` | `Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm` |
| Build | Tensor-NPU **AOT**, int4 per-channel + Hadamard, ekv4096, prefill 128 | quantized non-AOT, q4, ekv4096 |
| Size | 874,631,968 B | 600 MB (declared) |
| Repo | `litert-community/Gemma3-1B-IT-Tensor-NPU` (renamed; @xThr45hx) | `litert-community/Gemma3-1B-IT` |
| Backends | NPU only — every non-NPU backend fails `Input positions not found` | would run on CPU/GPU |

The staged bundle is **not a Tier 2 chat model on this device**: no CPU graph exists, and the NPU path stops
inside the vendor DarwiNN call. The catalog entry therefore keeps `sha256 = ""` even though the hash is now
known — filling it in would assert a verified download for an artifact the entry does not describe, and
`ModelDownloader.artifactFile()` hashes `gemma-3-1b-it.litertlm`, which is not the staged filename anyway.
The KDoc on the entry now states all of this so the next reader does not have to rediscover it.

---

## 16. Trailing `ERROR_CLIENT` from the remote recogniser (2026-10-12)

### Symptom
Every successful spoken turn logged a warning *after* the turn succeeded:

```
D SpeechIn: end of speech
D SpeechIn: end of speech     ← twice, ~8 ms apart
D CommandPipeline: Tier 1 called query.time …
W SpeechIn: error 5           ← ERROR_CLIENT, after the good turn
```

It was first assumed benign, then found to have one real consequence: `SpeechError.from(5)` maps
`ERROR_CLIENT` to `Unknown`, and that error was surfaced in the UI **on a turn that had actually
succeeded**.

### Root cause
SODA sits behind a `RemoteSpeechRecognitionService`. The second `onEndOfSpeech` is the service
noticing that this side already tore the recognizer down: `releaseRecognizer()` calls
`cancel()` + `destroy()` on a connection the remote is still using, so the remote posts
`ERROR_CLIENT` to the dying link. That arrives at `Listener.onError` after `onResults` has already
delivered the transcript.

`Listener.onError` then unconditionally called `onError(SpeechError.from(error))`, which
`AssistantSessionViewModel.onSpeechError` rendered as a failure. Nothing distinguished a *trailing*
error from a real one.

### The fix
`service/voiceinteraction/src/main/kotlin/com/assistant/voiceinteraction/speech/SpeechInput.kt`:

- a `private var resultDelivered = false` flag, documented with the mechanism above;
- set in `onResults` before `onFinal(text)`;
- reset at the top of each listen in `start()`, right after `setRecognitionListener(...)`;
- and `Listener.onError` returns early when it is already `true`.

Scoped correctly: because `start()` resets per listen, a genuine error in a *later* listen is not
suppressed. Only the one that follows this listen's own result is.

### The verification lesson (worth more than the fix)
`W SpeechIn: error 5` **still appears in logcat after the fix, and that is expected**. The
`Log.w(TAG, "error %d", error)` line sits at the top of `Listener.onError`, *before* the guard, so
the log line never did indicate whether the callback fired. A grep on it proves nothing either way.

What proves it is the UI. After the fix, a spoken turn renders as:

```
Ask Mom what time she's coming over
It's 3:35 PM
Current time · rule tier1/function-calling · 50%
```

with no error text anywhere — the same turn that previously showed a failure alongside the answer.

Generalisation: when a guard is added, check that any logging around it is either *inside* the
guarded region or explicitly understood to still fire. Otherwise the log becomes a way to convince
yourself the fix did not work.

## 17. Tensor NPU on Pixel 8 — the hex-patch, the real numbers, and the G3 FunctionGemma build (2026-10-13)

### 17.1 The NPU works. My own patch was the thing breaking it.

Box was used as ground truth: with `npu` checked, Box runs the
`Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm` bundle on the NPU. That
killed the earlier conclusion — recorded in §13 — that a non-Google app needs
Google's signing certificate to reach the TPU. **That verdict is withdrawn.**

The actual cause of the failure was a change we had made ourselves:

| | |
|---|---|
| What was patched | `libLiteRtDispatch_GoogleTensor.so` byte offset 47236 |
| What it contains | `thrVendorSetSystemAttributeStr(thr_context, "edgetpu_use_tpu_tachyon", "1")` → `"0"` |
| Why we patched it | the string `"Falling back to legacy Tachyon"` stopped appearing in logcat |
| What `"0"` does | forces the **modern SouthBound** path, which calls `getEdgeTpuFd` |
| Who refuses that call | `vendor.google.edgetpu_app_service@1.0-service`: `com.assistant is not in the EdgeTPU allowed list or signature mismatched` → `getEdgeTpuFd failed, error code -8` |
| What `"1"` (default) does | uses the **legacy Tachyon** path, which never calls `getEdgeTpuFd` |

So the allowlist error was a **self-inflicted detour**, not a wall. With the
library restored to its pristine state the NPU runs the graph end to end:

```
01:12:33.989  RegisterAccelerator: name=NpuAccelerator
01:12:33.989  [npu_registry.cc:30] NPU accelerator registered.
01:12:34.024  [dispatch_delegate_kernel.cc:203] Found async dispatch capabilities   (subgraph 1)
01:12:34.453  [dispatch_delegate_kernel.cc:203] Found async dispatch capabilities   (subgraph 2)
01:12:34.664  [dispatch_delegate_kernel.cc:793] MediaTek dispatch API returned contradictory buffer requirements
01:12:51.380  tasks.cc:586] … UNIMPLEMENTED: GetProfileSummary … LiteRT NPU Compiled Model  (prefill, ~17 s)
01:12:54.315  tasks.cc:806] … UNIMPLEMENTED: GetProfileSummary … LiteRT NPU Compiled Model  (decode, ~3 s)
01:12:54.435  DestroyAccelerator: name=NpuAccelerator
```

Gone: `Failed to get SB invocation context`, `Failed to create invocation context`,
`Node 0 (DISPATCH_OP) failed to prepare`, and the allowlist error entirely.
The two surviving warnings are benign — Box logs the identical
`MediaTek dispatch API returned contradictory buffer requirements`.

**Shipping requirement:** `libLiteRtDispatch_GoogleTensor.so` must be byte-identical
to the copy pulled from the vendor image
(`sha256 9151598c41284d00fb9649e94af7fd7417045ea0963b7a4615642fe1bf382e00`), in
both `service/llm/src/main/jniLibs/arm64-v8a/` and the app's `files/npu/`.

### 17.2 The methodological error, recorded because it nearly recurred

The patch was "verified" by grepping for the log string whose disappearance
motivated it. That proves only that the path *changed*, never that it changed
**correctly** — a classic false-positive verification, and a direct echo of the
earlier null-default bug in `AssistantSessionViewModel.kt`. Two more habits
came out of it:

1. When the user supplies an empirical claim, **test it** before theorising why
   it cannot be true. Two wrong conclusions here came from arguing against the
   user instead of trying their claim.
2. Never treat a runtime's *recovery* behaviour as evidence of the path it took.
   Box hit the same allowlist refusal and still completed
   `RunPrefillAsync status: OK` — the refusal is non-fatal for Box, which made it
   useless as a stopping signal.

### 17.3 Real NPU numbers, and why the NPU is the wrong tier for us

Measured on this Pixel 8 (user-reported, cross-checked against logcat timings):

| | prefill | decode |
|---|---|---|
| **Tensor G3 NPU** (Gemma3-1B int4-hadamard) | **~550 tok/s** | **~10 tok/s** |
| FunctionGemma 270M on CPU (4 threads) | 313 tok/s | 40.8 tok/s |

**The NPU is a prefill engine, not a decode engine.** The cascade's tiers are
decode engines — every turn pays decode per output token. Trading 40.8 → 10
tok/s on decode to win prefill is a bad trade, and `LlmEngines` encodes that
conclusion (CPU-4thread remains the Tier 1 backend). This also explains why the
TPU never looked attractive despite being a "Tensor" phone.

### 17.4 A successful NPU run still reports 0 tok/s — hence `NpuTimingProbe`

`GetProfileSummary` is `UNIMPLEMENTED` for the NPU compiled model, so the
library's `benchmark()` returns a completed run with zero rates. A zero rate is
indistinguishable from "the NPU did nothing", which is what produced the wrong
verdict in §17.1 in the first place.

`NpuTimingProbe` (`service/llm/.../benchmark/NpuTimingProbe.kt`) closes that gap
by driving `Session.runPrefill` / `Session.runDecode` directly and stopping the
clock around each. Sampling is pinned greedy (`topK = 1`) so no host-side RNG
enters the timed loop, and one warm-up decode is excluded because the first call
carries lazy NPU graph allocation. Reporting keeps the §13 convention that a
failed backend prints `unavailable:` and **never** a rate — that distinction is
the one that caused the original misdiagnosis.

### 17.5 Building a Tensor-G3 FunctionGemma: steps 2–4 done, step 5 blocked

Goal: int4-Hadamard, rank-2-FC FunctionGemma AOT-compiled for `Tensor_G3`.
Per the official recipe for `Gemma3-1B-IT-Tensor-NPU`.

| Step | Result |
|---|---|
| Weights | ✅ `litert-community/FunctionGemma_270M_Mobile_Actions` (**ungated**, no token). Same fine-tune the shipped q8 bundle came from |
| Export float | ✅ **68.7 s** — `model.tflite` 1,074,955,952 B (float; verified 248 FULLY_CONNECTED, 0 non-float weights) |
| Quantize `dynamic_wi4c_hr_afp32` | ✅ **14.9 s** — 1.00 GiB → **156.62 MiB** |
| Rank-2 FC surgery | ✅ **0.6 s** — **248 FCs wrapped**, 239 external buffers inlined |
| `aot_compile(target=Tensor_G3)` | ⛔ **blocked — proprietary compiler** |
| Bundle + verify | ⛔ unreachable |

Artifacts are preserved outside `/tmp` (which has been wiped repeatedly):
`/home/muneeb/Downloads/fg-npu-build/` (exports + `prefill_decode_int4hr_r2.tflite`,
sha256 `688869a3b113ae59ce5b5c7d659074bca8a8b4d6ed7368d14b23815cc921a72b`), and
the scripts plus upstream recipe in `tools/tensor-npu-build/`.

**Partitioning already succeeds**, which proves the graph is the right shape —
only the backend codegen step is missing:
`Partitioned subgraph<0>, selected 1284 ops … resulted in 1 partitions` and the
same for `subgraph<1>` with 1269 ops, i.e. exactly the expected `prefill_128` and
`decode` pair.

#### Why step 5 cannot be completed here

```
ERROR: [adapter_aot.cc:78] Failed to load Tensor TPU compiler library:
       liblitert_plugin_compiler.so: cannot open shared object file
```

`ai-edge-litert 2.2.0` ships the plugin **wrapper**
(`libLiteRtCompilerPlugin_google_tensor.so`, 1,984,048 B, and its `strings` do
list `Tensor_G3`…`Tensor_G7`). The wrapper `dlopen`s `liblitert_plugin_compiler.so`
— the actual Darwinn codegen compiler — by bare soname at runtime. That library
is **not publicly distributed**:

- `ai-edge-litert-sdk-google-tensor` (PyPI, versions 2.1.5/2.1.6/2.2.0/2.3.0) is a
  **13 KB stub** with no `data/` payload. Its own `TERMS_OF_USE.md` says verbatim:
  *"THIS GOOGLE TENSOR SOFTWARE DEVELOPMENT KIT DOES NOT INCLUDE THE COMPILER AND
  ASSOCIATED COMPONENTS (WHICH ARE GOVERNED BY A SEPARATE LICENSE AGREEMENT)."*
- Access is by application: `https://services.google.com/fb/forms/tensor_ml_sdk_experimental_access`
  ("Tensor ML SDK experimental access"), terms at
  `https://ai.google.dev/edge/litert/next/tensor_ml_terms`.
- Nothing published: HF and PyPI searches for the compiler/SDK names return 0
  models, 0 datasets, or 404.

An earlier note in this plan claimed the "beta compiler blob" was unnecessary
because PyPI shipped the plugin. **That was wrong** and is retracted: PyPI ships
only the wrapper. The recipe was right.

**Two caveats to record before spending anything on this.** First, the official
supported-SoC list is **Tensor_G6 and Tensor_G5 only** — Tensor G3 (this Pixel 8)
is absent, though the compiler's own strings still advertise `Tensor_G3`, and the
community G3 Gemma bundles prove G3 targets do compile and run. Second, our
device is a **G3**; the blog announcing SDK Beta lists Pixel 10/10 Pro/10 Pro XL/
10 Pro Fold. G3 FunctionGemma therefore remains a plausible but unproven outcome,
and §17.3 says it would not be a win for this cascade anyway.

#### The one route that bypasses the host blocker

The SDK Beta announcement describes distributing "the compatible runtime and
compiler libraries" via **Play Feature Delivery / AI Packs** (PODAI), i.e. the
compiler can land **on the device**, enabling LiteRT's documented *on-device
compilation* — which "only requires the management of a single model". If the
Pixel 8 ships that compiler, `prefill_decode_int4hr_r2.tflite` could be compiled
on the phone, sidestepping the host SDK entirely. **Untested** (no device this
session): probe `/system/lib64` and `/vendor/lib64` for a Tensor compiler lib
(`libedgetpu*`, anything `*compiler*`), and check `liblitertlm_jni.so` /
`libLiteRtDispatch_GoogleTensor.so` for an on-device compile entry point.

### 17.6 Build/toolchain notes worth keeping

Venv `/tmp/opencode/fgvenv`: `torch 2.13.0+cu130` (`litert-torch` needs
`torch<2.14.0`, and 2.14.1 is latest), `ai-edge-litert==2.2.0` (pinned),
`litert-torch 0.9.4`, `ai-edge-quantizer 0.9.0`, `litert-lm-builder 0.18.0`,
Python 3.14.7. `litert_torch.generative.export_hf` is an empty package; the real
entry point is `export_hf/export.py::export(...)`, whose `aot_backend` /
`aot_soc_model` params can drive the compile inline.

Recipe traps, all three hit or nearly hit:
1. **Never quantize `model_quantized.tflite`** — `export_hf` writes a default
   *int8* copy beside the float one; quantizing that is a double-quant that
   "compiles fine, SALADs on device". Always take the float `model.tflite`.
2. **Do not pass `google_tensor_sharding_intensity`** — the winning compile is
   LMS-only and bare (`google_tensor_enable_large_model_support=True`).
3. A **G3** FunctionGemma bundle does not exist publicly. Only
   `functiongemma-270m-ft-mobile-actions_Google_Tensor_G5/G6.litertlm` are
   published, and both are useless to us (G5 prefill loads but decode fails; G6
   fails warmup).

### 17.7 Delegated tools did nothing at all — the `ToolOutcome.Delegate` bug

Found while investigating the user's report that "set an alarm didn't work".
Both models were staged and Tier 0 routes the utterance correctly, so the
model was never the problem.

**Root cause.** `IntentToolExecutor` returns `ToolOutcome.Delegate(toolId,
intent, message)` for every tool that is genuinely another app's job — alarm,
timer, dial, SMS, WhatsApp, navigation, app open. That is the right design:
Android has no API to set an alarm, only an intent to suggest.

But **no caller ever fired the intent.**

- `CommandPipeline.spoken()` read `outcome.message` and kept nothing else.
- `AssistantSessionViewModel.exchangeFor()` read `result.spoken` and built an
  `Exchange` from it. `result.outcome` — which carries the intent — was dropped.
- `MainViewModel.run()` did the same on the typed path.
- A repo-wide `startActivity` grep found only three call sites, none of them
  tool-related.

So the assistant said "Setting an alarm for 7am", appended a trace line that
looked successful, and the intent was garbage-collected unopened.

**Why the test suite was green.** The spoken text was always plausible, so
asserting on it proved nothing — a `Done` outcome and a dropped `Delegate` are
indistinguishable from outside. This is the same failure shape as the Tier 1
null-default bug: the thing that was never wired cannot be observed by testing
the things around it.

**Fix.** `pendingIntent: PendingIntentLaunch?` on both UI states, carrying the
intent plus a monotonic `id`. The ViewModel publishes; the Activity collects
via `LaunchedEffect(pending?.id)` and launches. The ViewModel must not launch
it — it outlives the Activity across configuration changes.

Ordering is load-bearing: `consumePendingIntent()` runs in a `finally` **after**
`startActivity`. Clearing first would discard the intent on a failed launch and
reproduce the original silent no-op. `ActivityNotFoundException` is caught and
retracts the spoken claim (`reportLaunchFailure`), because the assistant has
already spoken success before the launch is attempted — on a bare AOSP image
"no app handles this" is routine, and showing a success that did not happen is
the one thing worse than not acting.

The trace now appends `· delegated to <handler label>`, resolved via
`queryIntentActivities` + `loadLabel`. (`resolveActivity` returns a
`ComponentName`, which has no user-facing name — it cannot produce a message.)

**Four tests added to `AssistantSessionViewModelTest`**, mutation-verified:
reverting the one line that parks the delegate makes **exactly those 4** fail and
nothing else.

1. `delegated tool publishes its intent for the activity to launch`
2. `consuming the pending intent clears it`
3. `successive delegates carry distinct ids`
4. `a locally handled tool clears a previously delegated intent`

Test note: `CommandPipeline` captures its `ToolExecutor` at construction, so
swapping an executor mid-test does not change behaviour. `DelegatingExecutor`
therefore returns `Delegate` only for `time.alarm.set` and `Done` for
everything else, mirroring `IntentToolExecutor`.

**Suite: 210 tests / 12 suites / 0 failures.**

### 17.8 What this cost, as a pattern

Three separate incidents in this project had the same shape: a value produced
correctly by one layer and consumed by nobody, or defaulted silently by a
missing argument. 198 green tests covered none of them. The only thing that
found each one was a device observation ("it runs fine in Box", "the alarm
didn't work"). Treat a green suite as evidence about the code paths the tests
*execute*, never about paths they merely surround — and when a user reports
something failing, believe it before theorising about why it cannot fail.

### 17.9 RETRACTED — the first int4-vs-int8 measurement was measuring my own harness

**The `int8 0.9335 / int4-HR 0.6269` table below is withdrawn.** It was graded
against a float "reference" that emitted punctuation soup, using a metric
(post-18-layer hidden-state correlation) that an 18-layer stack makes
uninformative, via inputs I had hand-assembled. Two independent faults; it
should never have been recorded as evidence.

```
| model                                    | mean corr | min   | max   |
| int8  (exp/model_quantized.tflite)       |   0.9335  | 0.6450| 0.9996|
| int4-HR + rank-2 (…_int4hr_r2.tflite)    |   0.6269  | 0.1009| 0.9862|
```

**What actually went wrong, in order of discovery.** I drove the TFLite
signature runners directly, which meant constructing embeddings, RoPE tables,
masks and the KV cache by hand. Five separate bugs hid behind it, and the
symptom that should have stopped me earliest was that **several variants
returned byte-identical output**:

1. embeddings missing the batch axis (`(128,640)` vs `(1,128,640)`);
2. the sin RoPE table came out `(1,64,1,256)` — half length — and XNNPACK
   reports a shape fault as the opaque `failed to reshape runtimeNode N`;
3. PAD columns were still visible to real tokens;
4. ⭐ **the KV cache was never written back** — prefill emits `kv_slice_k_N`
   while the inputs are named `kv_cache_k_N`, so the write-back guard never
   matched and decode ran against an all-zero cache. Symptom: logits
   byte-identical regardless of prompt, embeddings or RoPE layout;
5. `kv_cache_k` is `[1,1,1024,256]` but `kv_cache_v` is `[1,1,256,1024]`
   (transposed), so the write-back slice had to find the cache axis by size.

**The fix was to stop hand-building inputs.** `strings` on our own
`liblitertlm_jni.so` showed MiniJinja compiled in as Rust with the chat
template embedded, and the literal sentinel `<escape>` in it — which told me
prompt construction is a **runtime** concern, not a tokenizer concern. That
meant searching for the runtime itself, and **`litert-lm` 0.18.0 is on PyPI**.
It is the same code the phone runs, so it removed every unknown at once and
became the quality gate (§17.11).

Two lessons that outlive this project:

- **When a reference implementation of the whole pipeline exists, reproduce the
  pipeline instead of hand-building its inputs.**
- **A bisect that derives its feeds from the model's own `get_input_details()`
  cannot detect a metadata-vs-intent mismatch** — my first bisect "proved" all
  six input variants were fine, because it built correct shapes by
  construction. It exonerated the very thing under test.

Also worth keeping: grading on random embeddings gives 0.65 (int8) vs 0.48
(int4) and is worthless — deep layers diverge for both because an 18-layer
stack amplifies any perturbation.

### 17.10 Two latent instances of the same §17.8 pattern, closed

- `OpenApiToolBridge.execute()` mapped `ToolOutcome.Delegate` to `okJson` —
  reporting success to the model while discarding the Intent. Unreachable today
  because `LiteRtLmEngine` sets `automaticToolCalling = false` and executes
  through `CommandPipeline`; now returns `intent_not_launched` instead, so
  flipping that flag degrades loudly. **Not unit-tested**: the patched litertlm
  classes.jar is class-file major 65 (Java 21) and tests run on JVM 17, so the
  class cannot load — documented in-code rather than papered over.
- `ModelCatalog.GEMMA_3_1B` and `LlmEngines` still carried the *withdrawn*
  verdict that the NPU "stops inside `thrInvocationContextGet`". Both corrected
  to the measured position (NPU runs; ~550 prefill vs ~313, but ~10 decode vs
  ~40.8 — the NPU loses on the phase every tier is judged by).

### 17.11 The recipe screen: no int4 variant is shippable, and int8 wouldn't help

With `litert-lm` 0.18.0 driving the real runtime, the quality gate became
**generated text**, not hidden-state correlation. Six prompts matching the
app's actual tool ids, greedy decoding
(`SamplerConfig(top_k=1, top_p=1.0, temperature=1.0, seed=0)`), a **fresh
conversation per prompt**, and the float `split_cache=False` export as the
reference.

⚠️ The first version of this gate passed no `sampler_config`, so the runtime
used the model's own `generation_config` (top_k 64, top_p 0.95, `do_sample
true`) and every run drew a different sample. "Exact match 0/6" was measuring
the RNG. **Any sampling-based quality metric must pin the sampler first** or it
measures noise.

Also structural: the **split_cache=True export the NPU recipe requires is
CPU-incompatible** — its signatures carry no `input_positions`, so the CPU/GPU
executor rejects it with `!model_signatures.input_positions.empty() Input
positions not found`. That is the same error our app hit on device. So the NPU
path and the grading path are different layouts by necessity; valid, because
quantization error is a property of the weights, not the signature layout.

| recipe | model size | exact | tool name | well-formed |
|---|---|---|---|---|
| float (reference) | 276,920,944 | — | — | 6/6 |
| `dynamic_wi8c_hr_afp32` (all int8) | 298,313,056 | **4/6** | **3/6** | 6/6 |
| `dynamic_wi4c_hr_afp32` (**the recipe the NPU guide prescribes**) | 164,291,936 | 1/6 | 2/6 | **~2/6 — malformed** |
| `spec_mlp4_rest8` (MLP int4, everything else int8) | 262,923,616 | 1/6 | 1/6 | 6/6 |

Every candidate "ran without error" 6/6 — they *execute* and fail only on
quality, which is precisely the upstream "compiles fine, SALAD on device"
failure mode, now reproduced and measured.

**Two findings worth keeping:**

1. **Structure survives mixed int4 where pure int4 collapses.** Scoping int4 to
   the MLP projections removes every malformation — pure int4 emits
   unterminated calls, `showmaps}`, `create_10 minute timer}`, and binds
   `query.battery` to `call:open{app_name:Maps}`. Under `mlp4 + rest int8`,
   all six outputs are properly closed with `<end_function_call>`.
2. **But it is not free.** Exact text falls 4/6 → 1/6, and the model shrinks
   only 298 MB → 263 MB. The residual differences are pure **value drift**
   (`{time:7am}` → `{time:20:00:00}`, `2024` → `2022`), not format errors.

So the honest answer to "q4-quantize FunctionGemma for Tensor G3": **at this
stage the int4 recipe Google prescribes breaks this model, and no
mixed-precision arrangement recovers it to int8 quality.** That was a real
negative result — the screen covered plain int4, per-channel int4, two
blockwise variants, weight-only int4, int8, and three hand-built mixed recipes.

> ⛔ **SUPERSEDED by §17.13.** This section measured **PTQ-only** weights. The
> same recipe applied to **QAT-Hadamard-trained** weights reaches 6/6 correct
> tool names and 3/6 exact text, at 260 MB — smaller *and* better than the
> shipped bundle. **Do not read the verdict above as the final answer.**

Three `regex` behaviours cost three exports each and are worth writing down:

- Layer names are ~400-char paths
  (`.../Gemma3DecoderLayer_9/.../Gemma3MLP_mlp/torch.nn.modules.linear.Linear_gate_proj`);
  the matcher is **anchored**, so bare `gate_proj` matches nothing.
- **Later configs override earlier ones.** A `.*` catch-all added *last*
  silently clobbers the specific group and reverts the model to uniform int8.
  Catch-all first, specifics after.
- A narrow regex **silently leaves the embedder unquantized** — the 262144×640
  table is a single `arith.constant`, not a matmul, so it matches no layer-name
  regex and inflates the bundle to 1.44 GB.

And the hypothesis I took into this was **wrong**: I expected the tied
262k-vocab head to dominate int4 error. It does not — there is no separate
`lm_head` tensor, the vocab projection lives in the externalised embedder, and
the largest tensors in the model are the MLP projections at 1,310,720 elements
each, **~71% of every decoder layer**.

**Even a lossless int8 NPU build would not help this cascade.** Step 5 (AOT
compile) is still blocked on the proprietary compiler, and NPU decode is
~10 tok/s against CPU ~40.8. The NPU is a prefill engine; every tier here is
judged on decode. `mobile-actions_q8_ekv1024.litertlm` (284,426,240 B) remains
the right Tier 1 model, and the tensors this screen produced are diagnostic
artifacts, not deliverables.

### 17.12 Tooling the screen depended on (kept for reproducibility)

- `tools/tensor-npu-build/step2b_export_cpu.py` — `split_cache=False` float
  reference bundle. ⛔ `quantization_recipe` must be passed as a **string**;
  `export_lib.py:502` calls `.split(',')` on it, so the recipe object raises
  `AttributeError`.
- `tools/tensor-npu-build/step2c_export_cpu_quant.py` — quantize-and-bundle by
  recipe name.
- `tools/tensor-npu-build/step2d_export_mixed.py` — custom mixed-precision
  recipe from a JSON spec. The mechanism: `quantization_recipe` also accepts a
  **path to a `.json`** recipe, and a `ModelQuantizationRecipe` is just a JSON
  list of config dicts. ⛔ `export()` takes `model=<checkpoint path>` — it
  loads the model itself, so passing a loaded object makes it try to resolve
  the object as a repo id.
- `tools/tensor-npu-build/quality_gate.py` — the gate itself.
- `litert_lm` API facts worth not re-deriving: `create_conversation(system_message=…)`
  (**not** `system_instruction`); no `add_message` (only `send_message`);
  `tool_from_function` requires a **real callable** (it calls
  `inspect.signature`), so the tool name comes from `fn.__name__` — assigning
  `fn.__name__ = "time.alarm.set"` renders the declaration correctly;
  `Message` has no `.text`, the text is `reply.contents[0].text`;
  `<escape>` is **literal** in the real format and there is no `<bos>`.

### 17.13 QAT: the int4 result was a property of my *training scheme*, not of int4

§17.11 concluded no int4 recipe was shippable. That was measured on
**PTQ-only** weights and it **was overturned** once the weights were
quantisation-aware-trained against the same scheme the exporter uses.

**Corpus — built from the real registry, rendered by the real runtime.**
`data/intent/.../CatalogDumpTest.kt` dumps the 22-tool catalog to JSON rather
than having it transcribed (the model's real failure is *inventing tool names*,
so the corpus must carry our exact ids — a hand copy would drift invisibly).
`tools/tensor-npu-build/qat/make_corpus.py` renders each example through
`litert_lm`'s own `render_message_to_string` via a `SchemaTool(Tool)` subclass
that returns our schema verbatim. **Rendering costs ~1 ms per prompt**, so
there is no reason to hand-render anything — and the reason matters: my
hand-rolled renderer got `STRING_ARRAY → type:ARRAY` and `required` ordering
wrong, both only caught by diffing against the runtime.

⛔ `litert_lm.interfaces.Tool.get_tool_description()` must return
`{"function": {"name", …}}` or `create_conversation` raises. ⛔
`tool_from_function` infers types from **Python type hints**, so it can never
express our schema — never use it here.

**1320 examples, 22 tools, 4–6 tools per prompt** (matching
`Tier1Handler.DEFAULT_MAX_TOOLS = 6`), target shuffled within the declaration
order so it is not always first, and required params always filled so the model
is not taught to omit them.

**The trainer simulates exactly what the exporter does** — and getting this
wrong is what produced the false negative. Reading
`ai_edge_quantizer/algorithms/uniform_quantize/hadamard_rotation.py` first was
essential: the rotation is **block-diagonal along the last axis**, sized to the
largest power-of-two divisor of that axis (128 for every 640-wide projection,
1024 for `o_proj`, 2048 for `down_proj`), and it is applied to **both** X and W
because `Y = X·Wᵀ = (X·H)·(W·H)ᵀ`. Since `H` is orthogonal that is an
*equality*, so it can be simulated exactly in the forward pass.

| model | exact | tool name | output quality |
|---|---|---|---|
| non-QAT PTQ `dynamic_wi4c_hr_afp32` | 1/6 | 2/6 | malformed, wrong tools |
| QAT-**plain** → `dynamic_wi4c_hr_afp32` | 0/6 | 1/6 | `showmaps}`, `create_10 minute timer}` |
| **QAT-HR → `dynamic_wi4c_hr_afp32`** | **3/6** | **6/6** | **6/6 well-formed, real ids** |
| non-QAT `dynamic_wi8c_hr_afp32` (int8) | 4/6 | 3/6 | 6/6 |

**The mechanism, and why my first attempt taught the wrong lesson.** Training
against *plain* per-channel int4 while exporting the *Hadamard* scheme made
things **worse** (0/6 vs 1/6), which reads as "training hurts". It does not.
Plain int4 is the destructive scheme; the rotation is what makes 4-bit
tractable. Because the rotation is orthogonal it is function-preserving in
exact arithmetic, so the model stays coherent without being trained against it
— but training against it is still what teaches the weights to tolerate the
*residual* 4-bit error, and that is what fixes tool naming. Both facts had to
be true at once; training against plain simulated destroying the rotated
scheme rather than approximating it.

**Result: `q_qathr_wi4c` is 260,235,856 B — smaller than the shipped
`mobile-actions_q8_ekv1024.litertlm` (284,426,240 B), and better on naming.**
The first artifact in this whole investigation that improves on what the app
already runs. All six outputs are well-formed, correctly-terminated calls
using real catalog ids; the residual diffs are value drift (`7am`→`20:00`),
not format. Re-ran the gate independently: **byte-identical output** (greedy +
fixed seed is deterministic).

**Two smaller wins from the same corpus.** QAT-float itself fixed the base
model's worst defect — it no longer invents tool names (`turn_battery`,
`show_maps`, `set_alarm_set` → `query_battery`, `app_open`, `time_alarm_set`) —
and general fluency survived (`'The capital city of France is'` → `' Paris.'`).
So even the **int8** path gains from this run, independent of the NPU.

**Still blocked:** step 5 needs the Tensor compiler beta (signed up for).
Separately, step 6 `litert-lm-builder toml` needs a `model.toml` that our
`export_hf` run does not emit — that one is ours to fix and is not waiting on
Google.

### 17.14 Two oracles, ranked

Ordering learned the hard way across §17.9 and §17.13, in decreasing cost:

1. ⭐ **Decode the weights into a plain HF model and `generate` on plain
   English.** Catches a wrong dequantisation in seconds — it is how the tiled
   packing was caught. Any weight-level claim must pass this first.
2. ⭐ **End-to-end generated text through the real runtime**, against a float
   reference. This is what decided QAT-HR vs QAT-plain, and it is the only
   metric that has never misled us.
3. **Hidden-state correlation.** Misleading in both directions — chaotic
   amplification across 18 layers (§17.9), and confounded when reference and
   candidate are different fine-tunes (0.5 corr expected even when perfect).
4. **Per-tensor or per-layer weight error.** Honest about nothing: HR vs plain
   max-error was *better on `down_proj`, similar on `q_proj`, worse on
   `o_proj`*, i.e. it disagreed with the end-to-end outcome it was consulted for.

---

## 18. Tensor-G3 AOT compile for FunctionGemma — closed (2026-10-14)

§17.14 left two blockers: **step 5** (the Tensor compiler beta, "signed up,
awaiting `litert_plugin_compiler.tar.gz` BuildID 87ea807a") and **step 6**
(`litert-lm-builder toml` needs a `model.toml` that `export_hf` never emits).
**Both are now closed.** §17.14's "still blocked" text is stale.

### 18.1 The Tensor compiler arrived

BuildID `87ea807a` is installed inside the venv as
`ai_edge_litert_sdk_google_tensor/data/liblitert_plugin_compiler.so`. It is not
on `LD_LIBRARY_PATH` by default and the plugin loads it **by SONAME**, ignoring
`GOOGLE_TENSOR_COMPILER_LIB` — so exporting the env var does nothing and the
compile still dies in 0.1 s with `liblitert_plugin_compiler.so: cannot open
shared object file`. The whole fix is:

```bash
export LD_LIBRARY_PATH=/home/muneeb/Downloads/fg-toolchain/fgvenv/lib/python3.14/site-packages/ai_edge_litert_sdk_google_tensor/data:$LD_LIBRARY_PATH
```

With that, `apply_plugin` reaches 100% and `aot_compile` returns in **118 s**
with `failed_backends = []`, for both the non-QAT and the QAT-HR weight sets.
The §17 blocker had been an environment variable this whole time, not a licence
gate.

### 18.2 `model.toml` — harvest it, do not author it

`litert-lm-builder` has an **`unpack`** subcommand. Unpacking any existing
`.litertlm` emits a ready-to-use `model.toml` plus every section as a loose file:

```bash
litert-lm-builder unpack --path exp_qathr_npu/model.litertlm --output_dir unpack_qathr
litert-lm-builder toml --path unpack_qathr/model.toml output --path out.litertlm
```

The `toml` subcommand builds a bundle from scratch from that file — the two
`--path` flags are positional in the subcommand sequence (`… toml --path X
output --path Y`), which is why passing a bare output path fails with
`Unparsed args`. Schema (`litertlm_builder.py::from_toml_str`): top-level
`system_metadata.entries` plus a `[[section]]` list; each section needs
`section_type` + `data_path`; a `TFLiteModel` section **also** needs
`model_type` ∈ {`prefill_decode`, `embedder`, `aux`} or `from_toml_str` raises.
Valid section types: `LlmMetadata`, `ExecutorMetadata`, `EmbeddingMetadata`,
`TFLiteModel`, `TFLiteWeights`, `SP_Tokenizer`, `HF_Tokenizer`.

**The bundle recipe is therefore:** export float → `unpack` its own throwaway
`model.litertlm` → overwrite `Section3_*prefill_decode.tflite` with the AOT
output → `toml`. No hand-written metadata, no schema guessing.

⛔ **Trap G1 confirmed on our own export, not just the docs:**
`unpack`'s Section3 is **276,861,376 B = `model_quantized.tflite`, the default
int8 copy** — not the float `model.tflite`. So an unpacked bundle is
int8-in-section-3 until you overwrite it. This is why the double-quantisation
warning is not hypothetical here.

### 18.3 Bundle composition, measured

| Section | Shipped G3 (1B) | Ours (270M) |
|---|---|---|
| 2 `HF_Tokenizer_Zlib` | 5,586,320 | 5,631,872 |
| 3 `prefill_decode` (AOT) | **560,536,512** | **196,599,664** |
| 4 `embedder` | 308,286,768 | 174,069,040 (int8) |
| 5 `aux` | 152,352 | 111,464 |
| total | 874,631,968 | 376,484,712 |

The AOT step turns a **164,305,784 B** rank-2 int4 graph into a
**196,599,664 B** dispatch graph: **+32.3 MB of embedded bytecode**. Signatures
are unchanged by the compile — `prefill_128` 43 in / 36 out, `decode` 43 in /
37 out, identical before and after — and `strings` finds `DISPATCH_OP`, which
is the only way to confirm it is a real AOT graph. The shipped G3's Section 3 is
exactly the 560,536,512 B the recipe predicts for G4, which independently
confirms the pipeline is not drifting.

⛔ **No `_interpreter_wrapper`, no `get_op_details()`** on the AOT output —
`Interpreter` cannot introspect it. Use `strings` and the signature list.

⛔ **Python `Backend.NPU` takes no directory argument** (unlike Java's
`Backend.NPU(String)`), so `Engine(..., backend=Backend.NPU(dir))` dies with
`TypeError: NPU.__init__() takes 1 positional argument but 2 were given`. There
is no host-side way to execute a dispatch bundle; **device-only**.

**Embedder deliberately left at int8.** `embedder.tflite` is 671 MB (≈fp16 for a
262144×640 table) and the shipped G3 bundle's 308 MB Section 4 says Google did
**not** push the embedder to int4 either. int4-HR on the embedding table would
save ~84 MB but inject error at the first op after tokenisation, where it
propagates into everything. Not worth it; 376 MB is comfortably inside budget.

### 18.4 The good weights are now the compiled ones

The first successful compile ran on `build/prefill_decode_int4hr_r2.tflite`
dated **Oct 13 02:03** — the **non-QAT** graph, i.e. the 1/6-exact artifact. The
QAT-HR weights had only ever produced a `split_cache=False` CPU-layout bundle,
which the compiler path needs to be `split_cache=True`. The whole NPU pipeline
has since been re-run on `fgweights_qat_hr`:

| Step | Time | Output |
|---|---|---|
| export (float, split_cache=True, ekv1024) | 73.4 s | `model.tflite` 1,074,955,952 B |
| quantize `dynamic_wi4c_hr_afp32` | ~70 s | `prefill_decode_int4hr.tflite` 164,227,216 B |
| rank-2 FC surgery | 0.6 s | `prefill_decode_int4hr_r2.tflite` 164,305,784 B |
| `aot_compile` Tensor_G3 + LMS | 118.0 s | `prefill_decode_Tensor_G3.tflite` 196,599,664 B |
| `unpack` → swap → `toml` | ~40 s | **`npu/functiongemma_qat_hr_Tensor_G3.litertlm` 376,484,712 B** |

`litert-lm-peek` reads all 6 sections, version 1.7.0.

**The QAT-HR weights are provably inside, verified stage by stage** — not merely
"the two bundles differ", which would also be true of a nondeterministic compile:

| Artifact | sha256 |
|---|---|
| `build_qathr/prefill_decode_int4hr.tflite` (quantized from `fgweights_qat_hr`) | `a83a1e9c…` |
| `build/prefill_decode_int4hr.tflite` (quantized from the non-QAT weights) | `47320943…` |
| `build_qathr/prefill_decode_Tensor_G3.tflite` (AOT) | `6767e373…` |
| `build/prefill_decode_Tensor_G3.tflite` (AOT, non-QAT) | `f19cb05e…` |
| `unpack_qathr/Section3_…prefill_decode.tflite` | `6767e373…` = its own AOT output |
| `unpack/Section3_…prefill_decode.tflite` | `f19cb05e…` = its own AOT output |
| `npu/functiongemma_qat_hr_Tensor_G3.litertlm` | `bc3ecdc72e1748bd185acafaff6f3f7a8ca94bc2b8974dea56d0610cc4865377` |
| `npu/functiongemma_NOQAT_int4hr_Tensor_G3.litertlm` | `e2809499216caacc19232910e93575c2f9df6588faf2cdcdfe75a5c05469a656` |

Each unpacked Section 3 hashes **exactly** to the AOT output of its own build
directory, so the swap put the intended graph into each bundle and neither bundle
accidentally carries the other's weights.

🚩 **Naming landmine, now fixed.** The non-QAT bundle used to be called
`functiongemma_qat_hr_int4_Tensor_G3.litertlm` — i.e. a file whose name said
"QAT-HR" but whose Section 3 was `f19cb05e`, the **non-QAT** graph (the 1/6-exact
artifact). Both bundles are byte-identical in size (376,484,712 B), so size tells
you nothing. It is renamed `functiongemma_NOQAT_int4hr_Tensor_G3.litertlm`.
`stage_npu_bundle.sh` pushes `functiongemma_qat_hr_Tensor_G3.litertlm`, the
correct one — but if you ever rebuild by hand, **verify the Section 3 hash, never
the filename.**

### 18.5 Still open — and it needs the phone

**This bundle has never been executed.** Everything above is structural
verification; an AOT dispatch graph cannot run off-device (§18.3). The phone
`38291FDJH008YC` is currently **not connected** (`adb devices` empty), so the
whole chain — compile ✓, bundle ✓, **run ✗** — is one `adb` away from closing.
`stage_npu_bundle.sh` in `fg-npu-build/` does the push once it is back.

### 18.6 Fixed while waiting: the benchmark button measured the wrong model

The NPU bundle cannot be benchmarked while the CPU bundle is also staged, because
`MainViewModel.benchmarkModel()` resolved its fallback chain as

```kotlin
File(sandbox, fileName)
    ?: File(sandbox, DEFAULT_MODEL_FILE)
    ?: sandbox.listFiles()?.filter { it.extension == "litertlm" }?.minByOrNull { it.length() }
```

`DEFAULT_MODEL_FILE` is `"functiongemma-mobile-actions.litertlm"`, a name that has
never existed on the device, so **every** run fell through to `minByOrNull { length() }`
— *silently the smallest bundle*. With the 284 MB CPU FunctionGemma and the 376 MB
NPU bundle staged together, tapping the button measured the CPU model, printed a
clean pass, and never touched the NPU. That is the worst shape of bug: it does not
look like a failure, so it would have made the NPU verdict wrong twice over.
`stage_npu_bundle.sh` parks the CPU model as `.hidden` to dodge it — a workaround,
not a fix.

Now `ModelResolver` (app/src/main/kotlin/com/assistant/ModelResolver.kt, pure and
Android-free) owns the decision: an exact name wins, then the catalog default, and
only if both miss does it consider the staged bundles — where it takes the
**largest** and returns the rest as `skipped`, which `benchmarkModel()` renders
into the result text via `ambiguityNote()`. A guess is now visible.

8 tests in `ModelResolverTest`, **mutation-verified**: restoring
`sortedBy { it.length() }` + `emptyList()` fails exactly `picksLargestWhenTheNameIsAbsent`
and `namesWhatItSkipped` and nothing else. Suite **219 tests, 0 failures** (was 210);
`:app:assembleDebug` green.

Generalisable lesson, same shape as the `AssistantSessionViewModel` null-default
bug: *a fallback that always fires is not a fallback, it is the real code path.*
`DEFAULT_MODEL_FILE` never matched anything, so the branch that looked like an
edge case was in fact the only path — and it was wrong.

## 19. The NPU bundle works end to end — and the real bug was ours the whole time (2026-10-14)

### 19.1 The headline

```
NPU accelerator registered.
Found async dispatch capabilities   ×2        ← prefill_128 and decode, both fully dispatched
Tier 1: installed over functiongemma_qat_hr_Tensor_G3.litertlm (359 MiB)
Tier 1 called network.wifi with [enabled] (4 tools offered)
IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=true)}
```

QAT-HR weights → int4-HR Hadamard quantization → rank-2 FC surgery → Tensor G3 AOT
compile → dispatch delegate on the accelerator → correct tool call → executed.
Measured on the accelerator: **prefill 1639–1669 tok/s, decode 18.0–18.6 tok/s,
TTFT 0.13 s**, init ~5 s.

`network.wifi` is deliberately Tier-1-exclusive: Tier 0's 65 rules reach 17 of the
22 tools, and this is one of the 5 they cannot, so a pass here cannot have come
from the deterministic router.

### 19.2 ⭐ The bug: we discarded flawless tool calls

With `automaticToolCalling = false`, LiteRT-LM does **not** populate
`reply.toolCalls` — it hands back the model's raw output and leaves parsing to
the caller. `LiteRtLmEngine` read only `reply.toolCalls`, found it empty, and
classified every turn as prose. The raw text, captured from the Pixel 8:

```
<start_function_call>call:network.wifi{enabled:<escape>true<escape>}<end_function_call>
```

A perfect call — right tool, right argument, boolean correctly typed — thrown away
because it arrived in the wrong field. The tell was only visible after logging
`ToolResult.Answered(text)`: a decline message that says *what* the model said.

Fixed with `service/llm/src/main/kotlin/com/assistant/llm/FunctionCallParser.kt`:
prefer the structured field, fall back to parsing Gemma's markup. Handles the
`<escape>` sentinel (the *same* token opens and closes it, so it is not a tag
pair), commas inside escaped and quoted values, and nested JSON; returns typed
scalars so `enabled` stays a boolean rather than the string `"true"`. 13 tests,
including the verbatim device string, and `malformed input never throws`.

### 19.3 What the bisection cost, and what it taught

Every bundle "failed" Tier 1 identically, so five single-variable swaps each
looked like exoneration of a different component. All of them were measuring this
one constant defect:

| Candidate | Verdict | How |
|---|---|---|
| QAT vs non-QAT weights | **innocent** | both int4-HR bundles declined identically |
| `aot_compile` | **innocent** | pre-AOT bundle (`26074b20`) declined identically |
| rank-2 FC surgery | **innocent** | post-surgery graph graded 6/6 exact, byte-identical to reference, 248 FCs wrapped |
| embedder | **innocent** | int4 embedder swapped for the passing one, still declined |
| `prefill_128`-only chunking | **innocent** | *every* bundle has one prefill signature, including Google's shipping Gemma3 and the CPU bundle that scores 6/6 |
| Tensor G3 / dispatch | **innocent** | 1669 tok/s prefill, 1-of-1 nodes dispatched |
| **our response parsing** | **the cause** | `reply.toolCalls` is empty by design with `automaticToolCalling = false` |

The decisive control was transplanting the *known-good* 6/6 bundle's Section 3 and
4 into our `model.toml`: identical weights, 6/6 exact on the host gate, zero tool
calls in the app. That single result ended the search, because it proved the
weights were never the variable.

**The lesson generalises past this bug.** A bisection that exonerates every
candidate is a signal that the thing under test is not the thing that varies. I
had a device-side oracle the whole time and did not read it: the model's own
reply text was sitting in `ToolResult.Answered`, one `Timber.i` away, and the
decline message was swallowing it.

### 19.4 Incidental findings worth keeping

- **`aot_compile` can return `len(res.models) == 0`.** The Tensor_G3 compiler worker
  segfaults with an empty `INTERNAL` error on a 4-subgraph model (the
  `prefill_lengths=[128,256,512]` export) and on the int8-HR graph, with 21 GiB
  free — so it is not host OOM. **Assert `failed_backends == []` AND
  `len(res.models) == 1`** before `res.models[0]`. Consequence: **Tensor_G3 cannot
  compile more than the 2-subgraph `prefill_128`+`decode` shape**, which is why
  Google's own Gemma3 ships exactly two.
- **The `split_cache=True` NPU layout has never been functionally verified by
  anyone**, including on this model. Every host quality-gate result in this project
  was measured on the `split_cache=False` CPU layout, because the NPU layout is
  rejected by the grading executor (`!model_signatures.input_positions.empty()`).
  Host grading and NPU execution are mutually exclusive by construction.
- **The custom system instruction was a wrong hypothesis, tested and rejected.**
  `SYSTEM_INSTRUCTION` replaced LiteRT-LM's native function-calling preamble while
  the QAT corpus had been rendered *without* it, so it was a fair suspect; setting
  it to `""` changed nothing. Left in place at `""` with a KDoc recording the
  rejection, because the native preamble is what the corpus was trained against.
- **`NpuTimingProbe` remains broken on the NPU** (`Session is not prefilled yet`,
  47 s of silence) while the library's own `benchmark()` beside it reports correct
  numbers. It is redundant instrumentation: with `automaticToolCalling` semantics
  now understood, the honest fix is to stop calling it rather than keep patching
  a raw-`Session` path that nothing else uses.

### 19.6 NPU made the default for **both** tiers (2026-10-14)

Selection used to be one global rule — match the catalogued byte length, else take
the *smallest* file — with the KDoc claiming the CPU was the measured-best backend.
Both halves of that were wrong for the situation we are actually in.

**New: `ModelCatalog.AcceleratedArtifact` + `TierModelResolver` (pure, Android-free).**
The accelerator build of each tier is declared with an exact `bytes` and `sha256` —
real integrity checks, since we compiled these rather than downloaded them. Per
tier, in order: accelerator artifact by name → by byte length → catalogued CPU
artifact by name → by length → largest staged, with the rest reported. The flag
`acceleratorOnly` travels with the choice so the engine factory can skip a doomed
attempt.

**`LlmEngines`** grew `forChat` alongside `forTier1`, both over one private
`withBackend`. An `acceleratorOnly` bundle goes **straight** to `Backend.NPU` —
the old code discovered the shape by *failing* on the CPU, which cost a failed
init and an alarming error line on every cold start of every process.

⛔ **The old class KDoc argued NPU is the wrong backend** (wins prefill, loses
decode) and that was the reasoning behind the CPU default. Leaving it next to an
NPU default would have been a lie, so it now carries the real trade-off:

| FunctionGemma 270M int4-HR | CPU-4thread | Tensor G3 |
|---|---|---|
| prefill | 313 tok/s | **1639–1669 tok/s** |
| decode | **40.8 tok/s** | 18.0–18.6 tok/s |
| TTFT | 0.43 s | **0.13 s** |

At Tier 1's realistic ~350-token prompt that is ~1.3 s/turn on the NPU against
~1.6 s on the CPU, and the gap widens with prompt length. The deciding factor is
that the CPU build is not a *better* model, only a slower one. ⚠️ **Decode remains
the weak axis**: a Tier 2 turn that streams paragraphs will be slower on the
accelerator (11.0 tok/s) than on the CPU, and `withBackend` is already
parameterised per tier so that can be reversed for Tier 2 alone.

**Verified on the Pixel 8** (`files/models/` now holds all three bundles):
```
LlmEngines: Tier 1: …functiongemma_qat_hr_Tensor_G3.litertlm is an accelerator-only
            bundle; loading it on the Tensor NPU
AssistantApplication: Tier 1: installed over functiongemma_qat_hr_Tensor_G3.litertlm (359 MiB)
AssistantApplication: Tier 1: also staged, not used by this tier:
            mobile-actions_q8_ekv1024.litertlm, Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm
Tier1Handler: Tier 1 called network.wifi with [enabled] (4 tools offered)
IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=true)}
```
No failed CPU attempt at all, and the skipped bundles are named rather than hidden.
Gemma 3 on the same path: **`init=36.27 s prefill=566 tok/s decode=11.0 tok/s
ttft=0.32 s`**, CPU/GPU both `unavailable` (expected for an AOT bundle).

12 tests in `TierModelResolverTest`, **mutation-verified twice**: preferring the
CPU artifact before the accelerator one fails exactly 3 tests, and forcing
`acceleratorOnly = false` fails exactly 3 tests. Suite **255 tests, 0 failures**
(was 243).

⚠️ **Tier 2 has no pipeline stage.** `CommandPipeline` still goes Tier 0 → Tier 1
and stops; `ResolvedIntent.Escalate` is documented as future work. Gemma 3 is now
the *default bundle and backend* for `RoutingTier.CHAT_MODEL` and is verified
loading and computing on the accelerator, but nothing routes to it yet — so
"chat works" would still be a false claim.

⛔ **`NpuTimingProbe` is now visibly wrong in the UI**, printing
`Tensor-NPU unavailable: Failed to run decode: INTERNAL: Session is not prefilled
yet.` directly beneath the correct `Tensor-NPU init=36.27s prefill=566 tok/s …`
line, in the same text block. It is redundant — the library's own `benchmark()`
reports the numbers. The honest fix is to stop calling it.

### 19.5 Device state at close

- `files/models/`: `functiongemma_qat_hr_Tensor_G3.litertlm` (376,484,712) **and**
  `mobile-actions_q8_ekv1024.litertlm` (284,426,240). `ModelResolver` picks the
  largest, so Tier 1 runs the NPU bundle; the int8 CPU bundle stays as fallback.
- `files/hold/`: `Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm` (874,631,968).
- Suite **243 tests, 0 failures** (was 230).

## 20. Shrinking the 376 MB bundle — the embedder is an accident, not a decision (2026-10-14)

### 20.1 What the bundle is actually made of

| Section | Bytes | Share | Note |
|---|---:|---:|---|
| 3 `prefill_decode` (AOT, int4-HR) | 196,599,664 | 52% | 18 layers |
| 4 `embedder` (**int8**) | 174,069,040 | **46%** | one 262144x640 table |
| 2 tokenizer | 5,632,210 | 1.5% | |
| 5 aux | 111,464 | 0.03% | |

Measured via `ai_edge_litert.interpreter.Interpreter` (its API is **method-based**:
`it.num_subgraphs()`, `it.get_tensor_details()` returns **dicts** with keys
`name/index/shape/dtype/quantization_parameters`; `get_subgraph` does not exist, and
comparing `shape` to an int raises numpy truth-value errors — convert with
`[int(x) for x in np.atleast_1d(d['shape']).ravel()]`):

```
SECTION 3 (pre-AOT)  subgraphs=215 tensors=1519  largest=[2048,2048] fp32   <- NO vocab table
SECTION 4 embedder   subgraphs=2   tensors=11    arith.constant [262144,640] int8
```

**There is exactly ONE 262144x640 table and it is in Section 4.** Because
`tie_word_embeddings=true` and TFLite has no weight aliasing, it serves as both the
input lookup and the output projection. So the idea of pruning the *output*
vocabulary hard while keeping the *input* vocabulary full (voice input is arbitrary)
is **dead by construction** — it is one tensor, not two. Compression is a single
decision, which is also the good news.

The model is dominated by its vocabulary, not its depth: the table is 167.8 M params
against a 100.3 M param 18-layer body. `vocab_size=262144, hidden_size=640,
num_hidden_layers=18, intermediate_size=2048, num_attention_heads=4,
num_key_value_heads=1, head_dim=256`.

### 20.2 ⭐ The embedder is int8 by ACCIDENT, and my own KDoc rationalised it

The plan previously said "embedder deliberately left at int8 … would inject error at
the first op after tokenisation, where it propagates into everything. Not worth it."

That was **false**. `exp_qathr_npu/` contains BOTH `embedder.tflite` (float,
671,094,036 B) and `embedder_quantized.tflite` (int8, 174,069,040 B), and the latter
is produced by **`export_hf` itself** when `externalize_embedder=True`. I copied
export's *default* int8 embedder into the bundle and then wrote a paragraph
justifying it. The embedder was never quantized by AEQ at all.

**Google ships the opposite recipe.** `ai_edge_quantizer.recipe.gemma4_mixed48_hr`:
```python
gemma4_mixed48_hr = lambda: {
  'tf_lite_embedder':        dynamic_wi4c_hr_afp32(operation_name=TFLOperationName.EMBEDDING_LOOKUP),
  'tf_lite_per_layer_embedder': dynamic_wi4c_hr_afp32(operation_name=...EMBEDDING_LOOKUP),
  'tf_lite_prefill_decode':  dynamic_wi4c_hr_afp32(operation_name=...FULLY_CONNECTED)
                           + dynamic_wi8c_afp32(regex='per_layer', operation_name=...FULLY_CONNECTED),
}
```
`tf_lite_embedder` is our section. The `# Per-layer embeddings need 8 bits` clause is
Gemma 3n's Per-Layer Embeddings feature, which this model does not have, so it is a
no-op here. Variants: `gemma4_mixed48`, `_hr`, `_b32`, `_b64`.

### 20.3 ⭐ The experiment is far cheaper than it looks — NO AOT COMPILE NEEDED

`Quantizer.load_quantization_recipe` takes a **flat list** of
`{regex, operation, algorithm_key, op_config}` dicts — the section-keyed dict form
(`gemma4_mixed48_hr()`) is what a *section-scoped driver* consumes, not this API.
Passing the nested dict raises `TypeError: string indices must be integers, not 'str'`
at `recipe_manager.py:242 config['regex']`. So sections are quantized **per file**:

1. Quantize `exp_qathr_npu/embedder.tflite` (671 MB float) with
   `dynamic_wi4c_hr_afp32(operation_name=TFLOperationName.EMBEDDING_LOOKUP)` → an
   int4-HR embedder, **~84 MB**.
2. Repack the bundle with Section 4 = that embedder. **Section 3 is untouched, so
   there is no `aot_compile` step at all** — the embedder is a plain CPU graph, not a
   dispatch graph. That removes the Tensor_G3 compiler segfault risk (§19.4) from
   this experiment entirely and makes it ~2 minutes.
3. Stage and verify on device.

Corroboration for int4 and below on the embedding table specifically:
EmbeddingGemma (Google's own 300M model built from Gemma 3) trains at
**`e2_a8_f4_p4` = int2 embeddings**, and arXiv 2609.16391 measured embedding-only int2
retaining **97.6–100.5%** across 5 checkpoints with vocab to 262,144 (caveat: those
are *retrieval* embedding models, so suggestive rather than conclusive for an LLM
embedding layer).

Expected sizes: int4-HR embedder → bundle **376 -> ~292 MB (-22%)**; int2-HR embedder
→ **~250 MB (-34%)**.

### 20.4 What is explicitly OUT of scope, and why

- **MXFP4 / NVFP4** — GPU tensor-core formats (NVIDIA Blackwell, AMD CDNA). Tensor G3
  via LiteRT has int4/int8 hardware paths only.
- **SmoothQuant** — targets W8A8 *activation* quantization; we keep afp32 activations.
- **QuaRot** — Hadamard rotation. **We already have it**: `hr` in `wi4c_hr_afp32`.
- **AWQ / GPTQ** — need Hessian/activation calibration and custom GEMM kernels. The
  AOT compiler would not accept the resulting layout and we have no kernel source.
- **Tensor_G3 cannot compile >2 subgraphs** (§19.4), so larger prefill signatures are
  unavailable regardless.

### 20.5 The verification problem, stated honestly

The `split_cache=True` NPU layout **has never been functionally graded by anyone** —
the host quality gate rejects it (`litert_compiled_model_executor_utils.cc:384
!model_signatures.input_positions.empty()`), so host grading and NPU execution are
mutually exclusive by construction. **There is no cheap offline proxy for quality
here.** The only oracle is the device, and we have a good one:

- Tier-1-exclusive prompt `turn wifi on` (`network.wifi` is one of the 5 tools Tier 0's
  65 rules cannot reach, so a pass cannot be router luck).
- Pass = `Tier1Handler: Tier 1 called network.wifi with [enabled]` then
  `IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=true)}`.
- Each candidate bundle costs one staging push + one launch + one utterance (~2 min).

That is why each step below is gated on a *device* result, not a host number.

## 21. Plan of record

### Step 1 — delete the redundant probe (small, unblocks a clean signal)
`NpuTimingProbe` prints `Tensor-NPU unavailable: Failed to run decode: INTERNAL:
Session is not prefilled yet` **directly beneath** a correct
`Tensor-NPU init=4.90s prefill=1639 tok/s decode=18.6 tok/s ttft=0.13s` line in the
SAME UI text block. Its justifying KDoc claims "the library's own benchmark() reports
0 tok/s for a successful NPU run" — **measured false**; the library reports correct
numbers. It drives a raw `Session` API that nothing else uses (Tier 1 uses
`createConversation`/`sendMessage`), and its `Session is not prefilled yet` fault has
never been shown to affect Tier 1.
**Change:** remove `timedTimingProbe` and its call site in
`MainViewModel.benchmarkModel`; delete
`service/llm/src/main/kotlin/com/assistant/llm/benchmark/NpuTimingProbe.kt`,
`NpuTimingProbeTest.kt`, `NpuTimingProbeEndOfGenerationTest.kt`; clean the now-unused
imports. Suite drops from 255 to ~238, which is the honest count once dead code goes.
Rationale to record: the probe was written when the library reported no NPU numbers;
that premise expired, and continuing to patch a raw-`Session` path nothing else uses
is cost without benefit.

### Step 2 — the int4-HR embedder gate (~2 min, no AOT compile)
- Quantize `exp_qathr_npu/embedder.tflite` with
  `dynamic_wi4c_hr_afp32(operation_name=EMBEDDING_LOOKUP)`; assert the output is
  materially smaller than 174,069,040 B.
- Repack: reuse `unpack_qathr/model.toml`, overwrite Section 4 only, re-run
  `litert-lm-builder toml`. Section 3 stays `6767e373` (byte-identical check).
- Stage as a new name so the known-good bundle stays on the device; park the other
  bundles in `files/hold/` so `ModelResolver`/`TierModelResolver` cannot pick the wrong
  one.
- **Gate:** device `turn wifi on` produces a real tool call. Failure here means the
  embedder runtime has no int4 `EMBEDDING_LOOKUP` kernel — that is the answer, and it
  is still worth knowing because it bounds every further option.

### Step 3 — the int2-HR embedder gate
Same, with `dynamic_wi2c_hr_afp32(operation_name=EMBEDDING_LOOKUP)`. Only if Step 2
passes. Expect ~250 MB. Higher quality risk; device oracle only, so also re-run
`remind me to water the plants at 6pm` (`time.reminder.add`) to check a tool with a
*free-text argument*, not just a boolean — int2 damage would show up as argument
corruption before it showed up as a missing call.

### Step 4 — sensitivity-based mixed precision (design, then measure)
Research findings to act on: "int4 -> int8 upgrade typically provides greater accuracy
improvements than int8 -> BF16", so int8 is the efficient protection level; sensitivity
is measurable by Fisher information or condition number; down-projection layers
inherently demand higher precision than up-projection; attention projections and
embedding matrices are the named sensitive tensors; LLM-MQ keeps 0.5% of outlier
weights in FP16 and INT2 for the rest.
**Problem to solve first:** we have no host quality signal (§20.5), so we cannot rank
layer sensitivity by measurement. The honest options are (a) a proxy — weight-magnitude
/ per-layer reconstruction error on the float graph, which needs no model output and can
be computed offline — or (b) an unmeasured, literature-default split. Recommend (a),
and be explicit in the plan that it is a proxy, not a measurement.
**Also worth one measurement:** `dynamic_wi4b32_afp32` vs `wi4b64` vs plain per-channel.
Blockwise trades size for scale granularity; quantify the scale overhead exactly
(`blocksize` scales at fp32 = 1 bit/weight at b32, 0.5 at b64) before assuming b32 is
cheap.

### Step 5 — vocabulary trimming: the big lever, with its real cost
By far the largest available reduction: 262144 -> ~65536 is 4x on 46% of the bundle,
taking it from 174 MB to ~42 MB (int8) or ~21 MB (int4) and the bundle to **~104 MB /
~83 MB**.
Evidence it works for small models: Ushio et al. 2023 dead-token removal; SqueezeBits
notes the embedding layer is 25–30% of 0.5–2B SLMs (we are far worse than that);
COLING 2025 finds moderate reduction balances efficiency and accuracy and that
**fine-tuning recovers accuracy**, with task-arithmetic reduced-vocab models able to
match or exceed baselines; Forward-Propagation-Pruning holds to ~70% embedding
compression before sharp decline; the HF GLU-pruning blog explicitly targets "a highly
specific model that only uses a very specific portion of its input vocabulary".
**Our specific problem:** §20.1 established the input and output vocabularies are the
SAME tensor, so trimming removes input vocabulary too. Voice input is open-ended, so
the "dead token" set must be computed over realistic assistant speech, not over the
1320-row QAT corpus. And recovery needs a fine-tune, which is the single largest piece
of work in this plan by far.
**Recommendation:** do Steps 1–3 first (hours, low risk, verified), then treat trimming
as a separate project with its own QAT run, not a continuation of this one.

### Explicitly NOT in this plan
- **Tier 2 still has no pipeline stage.** `CommandPipeline` goes Tier 0 -> Tier 1 and
  stops; `ResolvedIntent.Escalate` is documented future work. Gemma 3 is the default
  bundle and backend and is verified loading and computing on the accelerator, but
  nothing routes to it, so "chat works" would be false.

## 22. Results: INT4-HR embedder shipped, INT2 rejected on evidence (2026-10-14)

### 22.1 Step 1 — the redundant probe is gone, and a false KDoc is corrected
Deleted `NpuTimingProbe.kt` + `NpuTimingProbeTest.kt`, removed `timedTimingProbe` and its
call site from `MainViewModel.benchmarkModel`. `BenchmarkRunner().run(...).summary()` is
now the entire result string.

⛔ While doing it, found a claim **I had written down as fact and that is measured
false**: `BenchmarkRunner`'s class KDoc said the library "reports 0 tok/s" for a
successful NPU run because `GetProfileSummary` is UNIMPLEMENTED, and that the probe
existed because "only the probe can see the NPU's" rate. The library reports
`prefill=1639 tok/s, decode=18.6 tok/s, ttft=0.13s`. Rewrote it as an explicit "a claim
in this file was measured FALSE and has been corrected". Suite **238 / 0** (was 255; the
−17 were the probe's own tests, the honest count once the dead code went).

### 22.2 Step 2 — INT4-HR embedder: SHIPPED
`quant_emb.py build_emb_i4 wi4c_hr` → 7.5 s, `embedder_quantized.tflite` =
**90,251,856 B** (from 174,069,040 int8).

⭐ **The result is byte-identical (`df0772309b7e55ad`) to
`q_qathr_wi4c/embedder_quantized.tflite`** — the embedder inside the host quality-gate
reference bundle that scores **6/6**. So the INT4 embedder is not merely device-passing,
it is *the same file the host gate already validated*. §20.3's claim that no AOT
compile is needed held: Section 3's sha stayed `6767e373…` before and after packing.

| | bytes | vs original |
|---|---:|---:|
| original (INT8 embedder) | 376,484,712 | — |
| **INT4-HR embedder (shipped)** | **292,664,168** | **−22.3%** |

Both Tier-1-exclusive gates pass:
```
Tier 1 called network.wifi with [enabled]      → exec network.wifi {enabled=Bool(enabled=true)}
Tier 1 called time.reminder.add with [text]    → exec time.reminder.add {text=Text(value=water the plants at 6pm)}
```
Zero embedder / int4-kernel / dequant warnings. The second is the one that matters: a
**free-text argument** survived INT4 byte-exactly.

### 22.3 Step 3 — INT2-HR embedder: REJECTED, and it is the interesting result
`quant_emb.py build_emb_i2 wi2c_hr` → 8.3 s, embedder = **48,308,816 B**, bundle =
**250,721,128 B (−33%)**. It loads on the NPU fine. It fails the first gate:

```
Tier 1 declined: model answered instead of calling a tool:
<start_function_call>call:network.wifi{network.bluetooth{arrival:<escape>turn on or off.<escape>,
parameters:<escape>enabled{arrival:<escape>true<escape>}<end_function_call>
<start_function_call>call:network.appraisal{application service}<end_function_call>…
```

Read it carefully. The model has the **right tool** (`network.wifi`) and the **right
value** (`true`), and the semantic tokens are all intact — but every **structural**
token is wrong: `{` decoded as `network.bluetooth`, `:` as `arrival`, `}` as
`parameters`. It then degenerates into repeating `call:application service<escape>}`.

⭐ **Conclusion: INT4 is the floor for byte-exact tool-call markup, and the failure is
information-theoretic, not cosmetic.** Rare structural punctuation tokens are the first
thing to degrade under aggressive embedding quantization; common semantic tokens
survive. That is exactly why the output still *sounds* right while being unparseable —
and why "it generated a valid-looking tool call" was never a sufficient gate. This is
also the concrete shape of the EmbeddingGemma `e2_a8_f4_p4` risk: it is fine for
embedding *retrieval* quality and fatal for *syntax*.

Ship INT4. Record INT2 as measured-and-rejected rather than leaving it as a maybe.

### 22.4 Blockwise scales: measured, rejected
| embedder recipe | bytes |
|---|---:|
| INT8 (export default) | 174,069,040 |
| `dynamic_wi8c_hr_afp32` | 174,137,936 |
| `dynamic_wi4b32_afp32` | 94,377,472 |
| **`dynamic_wi4c_hr_afp32`** ✅ | **90,251,856** |
| `dynamic_wi4b64_afp32` | 89,134,592 |
| `dynamic_wi4c_afp32` (no HR) | 90,182,960 |
| `weight_only_wi4_afp32` (no HR) | 90,183,184 |

b32/b64 are **worse** than plain per-channel INT4-HR at this width for a 262,144-row
table. §21 Step 4's blockwise question is answered empirically: skip it.

### 22.5 Defect found and fixed: uncatalogued bundles re-learned the shape by failing
The first INT4 run logged `Tier 1 engine failed to initialize` then `did not come up on
CPU-4thread … retrying on the Tensor NPU` — the exact noise §19.6's `acceleratorOnly`
short-circuit exists to prevent. `TierModelResolver` only sets that flag when a bundle
matches a `ModelCatalog.AcceleratedArtifact`, and the new INT4 bundle did not.
**Fix:** `FUNCTION_GEMMA_NPU` now describes `functiongemma_qat_hr_emb_i4_Tensor_G3.litertlm`
(292,664,168 B, `6661835e…`) with a KDoc recording the INT8 baseline, the INT4 result,
the INT2 rejection with its actual malformed output, and the blockwise numbers.
Verified: `Tier 1: … is an accelerator-only bundle; loading it on the Tensor NPU` with
**no** failed CPU init, followed by a passing `time.reminder.add` gate.

### 22.6 Still open, in order
1. **Step 4 — sensitivity-based mixed precision.** Now smaller in scope: the embedder
   question is settled (INT4), so this is about *which* prefill_decode tensors earn
   INT8. Still blocked on having no host quality signal for the `split_cache=True`
   layout (§20.5), so any ranking must be labelled a proxy, not a measurement.
2. **Step 5 — vocabulary trimming.** Unchanged as the big lever (262144 → 65536 would
   take the table to ~42 MB and the bundle to ~104 MB) and unchanged as the largest
   piece of work: it needs a fine-tune, and §20.1 proved input and output vocabularies
   are one tensor, so voice input constrains the "dead token" set.
3. **Tier 2 has no pipeline stage.** `CommandPipeline` stops at Tier 1;
   `ResolvedIntent.Escalate` is documented future work. Gemma 3 loads and computes on
   the accelerator but nothing routes to it, so "chat works" would still be false.

## 23. The QAT corpus cannot represent negation (2026-10-14)

### 23.1 The finding
A device sweep for "is INT4 already breaking anything?" turned up something INT4 is not
breaking: **`turn the wifi off` → `exec network.wifi {enabled=Bool(enabled=true)}`**.
Wrong polarity, reproducible.

The cause is the training data, not the quantizer. `fg-npu-build/qat_corpus.jsonl`
(1320 rows, cols `tool`/`prompt`/`target`) has **`rows whose target contains 'false'`: 0**.
Every `enabled` label in the corpus is `true` — including every negative phrasing:

| tool | negative phrasings, all labelled `enabled=true` | rows |
|---|---|---:|
| `network.wifi` | disable wifi · turn off wifi · switch wifi off | 26 |
| `network.airplane` | turn off airplane mode · disable airplane mode | 32 |
| `network.bluetooth` | disable bluetooth · turn off bluetooth | 29 |
| `setting.dnd` | do not disturb off · turn off do not disturb | 21 |
| `device.flashlight` | torch off · turn the flashlight off | 23 |
| | **total** | **131 (9.9%)** |

Only these 5 of the 22 tools carry a boolean; `media.play`/`media.pause` are unaffected.
⛔ Four of the five — wifi, airplane, bluetooth, dnd — are **Tier-1-exclusive**. The
tools Tier 1 exists to serve are exactly the ones whose polarity signal is untrained.

### 23.2 Why the observed error rate is worse than the label rate
Spot-checked 12 polarity utterances on device: **10 of 12 correct**. The base model's
polarity knowledge survives the fine-tune and overrules the bad labels most of the time.
So the failure mode is **inconsistency (~17% on polarity for Tier-1-only tools), not
systematic breakage** — which is worse in practice, because it cannot be predicted from
the utterance and so cannot be corrected by rule-matching the phrasing that failed.
Both failures were "off"-related, and one (`switch wifi off`) is an in-corpus phrase.

This is the mirror image of the INT2 failure (§22.3): there the *punctuation* broke and
the output still looked plausible. Here the *semantics* are only sometimes wrong and the
output usually looks fine. Both say the same thing — **"it produced something that looks
reasonable" is not a gate.**

### 23.3 Fixed as data: `fix_corpus_polarity.py`
New script `fg-npu-build/fix_corpus_polarity.py` writes `qat_corpus_fixed.jsonl`
(1320 rows, **131 relabelled, 300 boolean rows verified, 0 mismatches**, original left
untouched — still 0 false labels).

Polarity comes from an **enumerated per-tool table of the utterances that actually
appear in the corpus**, not a fuzzy regex over free text. **An unrecognised utterance
aborts the run** (verified: injecting `'flip the wifi cap'` exits 1 with the reason).
That is deliberate: a corrector that silently skips rows it does not recognise would
reproduce the exact failure it exists to fix, and would look like it had worked.

⛔ The corpus **generator does not exist anywhere on disk** —
`grep -rln "qat_corpus|start_function_declaration>declaration:" --include=*.py` over
`~/Downloads` returns nothing, and `recipe/` contains only `fc_rank2_surgery.py`,
`gemma3_int4hr_recipe.py` and two markdown docs. `gemma3_int4hr_recipe.py` is a
*quantizer* recipe, not a trainer. So the corpus was generated ad hoc and never
committed, which is why this defect survived.

### 23.4 Consequence: re-QAT is not available today
Using the corrected corpus means re-running QAT, and **there is no training entry point
to re-run.** That is a project, not a step: a trainer for FunctionGemma with the
Hadamard rotation, and it would invalidate the NPU bundle we have just validated
end-to-end. So the polarity defect cannot be fixed in the shipped weights without that
investment. The decision is §24.

### 23.5 §21 Step 4 is closed: do not do the mixed-precision pass
Across every gate run against the shipped INT4 bundle — `network.wifi` on/off variants,
`network.airplane`, `network.bluetooth`, `setting.dnd`, `time.reminder.add` with a
free-text argument — there has been exactly **one** class of failure and it is a
**labelling** defect. INT4 is holding. Promoting tensors to INT8 would grow the bundle to
fix nothing. §21 Step 5 (vocabulary trimming) is untouched and still stands.

## 24. Polarity error rate, measured on the shipped INT4 bundle (2026-10-14)

### 24.1 Result: 16/18 correct, and the errors are concentrated rather than spread
18 polarity utterances run against `functiongemma_qat_hr_emb_i4_Tensor_G3.litertlm` on
the NPU, greedy sampler.

**POSITIVE — 7/7 correct:** turn on wifi · turn the wifi on · enable wifi · switch wifi
on · turn on bluetooth · turn on airplane mode · turn on do not disturb.

**NEGATIVE — 7/9 correct:**

| utterance | expected | got |
|---|---|---|
| turn off wifi | false | false ✓ |
| disable wifi | false | false ✓ |
| turn off the wifi | false | false ✓ |
| turn off bluetooth | false | false ✓ |
| disable bluetooth | false | false ✓ |
| turn off airplane mode | false | false ✓ |
| torch off | false | false ✓ |
| **switch wifi off** | false | **true ✗** |
| **turn the wifi off** | false | **true ✗** |

**89% overall; both failures are wifi "off", and both are reproducible**
(`switch wifi off` 2/2, `turn the wifi off` 3/3).

### 24.2 What the concentration tells us
1. **Every positive is right; every failure is a negative.** That is the §23 signature
   exactly: 131 mislabelled `enabled=true` rows teach "off phrasings → true", and the
   base model's polarity knowledge only partly overrules them.
2. **The failures are wifi-specific, not tool-specific.** airplane / bluetooth / dnd /
   flashlight negatives are 100% correct. `network.wifi` has the most mislabelled rows
   (26) and the most phrasings (6), so the thinnest supervision per phrasing.
3. ⛔ **`silence my phone` is a different failure entirely**: the model emitted
   `call:network.dial{recip…` — the **wrong tool**, not a wrong argument. No polarity
   policy fixes that, and it must not be counted as one.

### 24.3 Harness bugs this round — each one silently produces plausible wrong results
- `adb shell input text` needs **`%s`** for spaces, **not `%20`**.
  `urllib.parse.quote(..., safe='')` yields `turn%20on%20wifi`, which matches no rule and
  returns a bare TIMEOUT for every utterance. Use `text="${phrase// /%s}"`.
- **The IME covers the Run button.** Tapping the EditText opens the soft keyboard and a
  tap at (200,1005) lands on the keyboard, so the app re-runs whatever stale text was
  already there — producing a real result for the *wrong* prompt. Order must be: tap
  EditText → `KEYCODE_DEL` ×50 → `input text` → **`KEYCODE_BACK`** → assert the
  EditText's `text` attribute via `uiautomator dump` → tap Run. Assert
  `dumpsys input_method | grep mInputShown=false` first.
- **`logcat -c` must come AFTER reading the result**, or the evidence is gone.

⚠️ One `turn off do not disturb` run returned `true` and the next `false` under a greedy
sampler. Not explained. The IME race above can do exactly this via residual text, so it
is **unresolved, not evidence that the NPU is non-deterministic**. Re-check with the
text attribute asserted before Run.

### 24.4 §21 Step 4 is answered: do NOT do sensitivity-based mixed precision
Every gate run on the shipped INT4 bundle — `network.wifi` across 6 phrasings,
`network.airplane`, `network.bluetooth`, `setting.dnd`, `device.flashlight`, and
`time.reminder.add` with a free-text argument — has produced exactly **one** class of
failure, and it is a **labelling** defect, not a precision defect. Promoting tensors to
INT8 would grow the bundle to fix nothing. **Close the step.**

### 24.5 Recommendation for the polarity gap
Two options, and they are not mutually exclusive:

**(a) Deterministic Tier 0 ownership of toggle polarity — recommended now.**
Add Tier 0 rules for the 4 Tier-1-exclusive toggles (`network.wifi`,
`network.airplane`, `network.bluetooth`, `setting.dnd`) that extract polarity with an
explicit off-phrase list. Tier 0 is already 65 rules covering 17 of 22 tools, so this is
idiomatic for the cascade, needs no model, no re-QAT and no bundle change, and it removes
the only demonstrated failure class outright. It also leaves Tier 1 doing the part it is
demonstrably good at — extracting free-text arguments (`water the plants at 6pm` was
byte-exact) and multi-slot intents — instead of the part where it is 89%.
**(b) Re-QAT on `qat_corpus_fixed.jsonl`** — the correct long-term fix. Blocked on §23.4:
there is no QAT trainer on disk. Note that fixing the corpus also requires **adding**
polarity coverage the generator currently lacks (only `silence my phone` covers `setting.dnd`
negatives informally, and `switch wifi off` is the only in-corpus wifi-off phrasing that
fails), so a straight re-run may not fix the wifi case on its own.

Also worth deciding separately: `silence my phone` → `call.dial` is a **tool-selection**
error, and if Tier 0 takes the toggles it will take that phrase too.

## 25. Tier 0 now owns toggle polarity — the bug was a phrasing gap, never quantization (2026-10-14)

### 25.1 The real root cause
`toggleRules()` in `data/intent/src/main/kotlin/com/assistant/intent/routing/AssistantRules.kt`
only ever generated three shapes, with the polarity token **immediately after the verb**:
```
^(?:turn|switch|put)\s+(on|off)\s+(?:the\s+)?$noun$
^$noun\s+(on|off)$
^(?:enable|disable)\s+(?:the\s+)?$noun$
```
Checked against the two utterances that actually failed on device:

| utterance | Tier 0 | device |
|---|---|---|
| `switch wifi off` | **NO MATCH** | wrong (`true`) |
| `turn the wifi off` | **NO MATCH** | wrong (`true`) |
| `turn on wifi` | `['turn']` | correct |
| `turn off the wifi` | `['turn']` | correct |
| `disable wifi` | `['enable']` | correct |
| `turn off wifi` | `['turn']` | correct |

**The rule set could not parse verb-noun-polarity word order at all**, so those two
utterances fell through to Tier 1, where the model guessed and got polarity wrong.

⭐ **Tier 0 and Tier 1 failing on exactly the same two word orders is the proof** that
this was a phrasing-coverage gap and not a precision defect — and therefore that **no
amount of re-quantization would ever have fixed it**. That is also why §22's INT2
finding, §23's mislabelled corpus and §24's error rate all pointed at the same two
sentences while the real cause stayed invisible: every one of them was measured on the
hardware, and the hardware was never the layer at fault.

### 25.2 The fix
Two generated forms inside `toggleRules()`, so all four toggle tools get them with no
per-tool duplication:
- `$prefix/noun-last`  `^(?:turn|switch|put)\s+(?:the\s+)?$noun\s+(on|off)$`  priority 1
- `$prefix/enable-last` `^(?:enable|disable)\s+(?:the\s+)?$noun\s+(on|off)$`  priority 5

`toggleRules` KDoc now records that the missing form was a **measured bug with a cited
failure**, not a hypothetical, so nobody "simplifies" it away later.

### 25.3 Tests — 6 new, mutation-verified
In `RouterGoldenTest`: `switch wifi off is the device regression`, `turn the wifi off is
the device regression`, `the article does not change the polarity`, `noun-last polarity
is parsed for every toggle tool` (bluetooth/airplane/dnd), `noun-last does not swallow
trailing words`, `enable-last word order is also covered`.
Mutation: replacing both new regexes with `never-matching-xyzzy` fails **exactly 5** of
the 6; `noun-last does not swallow trailing words` correctly still passes because its
correct outcome (`Escalate`) holds either way.
⚠️ The anchor test initially asserted `isNull()` and failed — the real result is
`Escalate(no deterministic rule matched; likely domains: connectivity)`, which is the
*correct* behaviour. Switched to the file's existing `escalate()` helper asserting
`domains doesNotContain("CONNECTIVITY")`. **The assertion was wrong, not the code.**
Suite **244 / 0** (was 238).

### 25.4 Device verified — with the model REMOVED from `files/models/`
So anything that answers is unambiguously Tier 0:
```
switch wifi off          -> exec network.wifi {enabled=Bool(enabled=false)}      ✓ was WRONG before
turn the wifi off        -> exec network.wifi {enabled=Bool(enabled=false)}      ✓ was WRONG before
switch wifi on           -> exec network.wifi {enabled=Bool(enabled=true)}       ✓
turn the wifi on         -> exec network.wifi {enabled=Bool(enabled=true)}       ✓
turn off wifi            -> exec network.wifi {enabled=Bool(enabled=false)}      ✓
wifi off                 -> exec network.wifi {enabled=Bool(enabled=false)}      ✓
turn off airplane mode   -> exec network.airplane {enabled=Bool(enabled=false)} ✓
put airplane mode on     -> exec network.airplane {enabled=Bool(enabled=true)}  ✓
put airplane mode off    -> exec network.airplane {enabled=Bool(enabled=false)} ✓
enable bluetooth         -> exec network.bluetooth {enabled=Bool(enabled=true)} ✓
switch bluetooth off     -> exec network.bluetooth {enabled=Bool(enabled=false)} ✓
do not disturb on        -> exec setting.dnd {enabled=Bool(enabled=true)}      ✓
turn do not disturb off  -> exec setting.dnd {enabled=Bool(enabled=false)}     ✓
```
The §24 figure of 16/18 is now **18/18 by construction** for these tools, and Tier 1 is
left doing what it is demonstrably good at: free-text arguments (`water the plants at
6pm` byte-exact). `switch bluetooth on` and `disable bluetooth` were not re-verified on
device this round (the UI went flaky, not a routing gap — both are covered by the host
golden suite). The model has been restored to `files/models/`.

### 25.5 Harness traps this round — every one produces a plausible WRONG result
- **`KEYCODE_DEL ×50` races the IME and eats the typed text.** Proven by reading the
  EditText `text` attribute: an utterance intended as `turn off airplane mode` was in
  the field as `plane mode`, and the router dutifully reported
  `Tier 1 not installed; escalating plane mode` — a correct response to garbage input.
  Use **`input keycombination 113 29` (CTRL+A) then ONE `input keyevent 67`**.
- **Always read the EditText `text` attribute via `uiautomator dump` before Run.** It is
  the only way to know what was actually submitted.
- ⛔ **`logcat -c` must be issued immediately before the tap, and `tail -1` must be
  scoped per utterance.** My batch harness grepped `tail -1` over the whole buffer, so an
  utterance that logged nothing silently inherited the *previous* utterance's result and
  looked correct. That is precisely how a fix can appear to work when it does not.
- Working order: tap EditText → CTRL+A → DEL → `input text "${phrase// /%s}"` →
  `KEYCODE_BACK` → verify field → `logcat -c` → tap Run (200,1004) → sleep ~9.

### 25.6 What this does and does not close
Closes: the demonstrated polarity failure, without a re-QAT, without a bundle change and
without touching the model. §23's corrected corpus (`qat_corpus_fixed.jsonl`, 131 rows)
stays on disk but remains **inert** — no QAT trainer exists (§23.4).
Still open:
- `silence my phone` → `call:dial` is a **tool-selection** error, not polarity, and no
  polarity policy fixes it. If Tier 0 owns the toggles it should claim this phrase too,
  but it is genuinely ambiguous between `setting.dnd` and `device.volume` and has been
  left unimplemented rather than guessed.
- §24.5 option (b), re-QAT on the corrected corpus — blocked, and note it would also
  need *new* negative coverage, since the generator produced only one wifi-off phrasing
  (`switch wifi off`) and that is the one that failed.
- §21 Step 5, vocabulary trimming — still the big lever, still needs a fine-tune.
- **Tier 2 has no pipeline stage.** `CommandPipeline` stops at Tier 1, so Gemma 3 loads
  and computes on the accelerator but nothing routes to it.

## 26. Plan: correct the test tool, then finish the open work (2026-10-14)

Order: **A** first because it unblocks every future device check. Then **B1**, which is
the largest gap the user can see. **B2** is one decision. **B3** and **B4** are large and
come last.

### Part A — Correct the test tool

Five faults have each produced a result that looked correct and was not. The correct
answer is not "remember the right adb incantation" but one script that cannot be used
wrong. Each rule below maps to a fault that actually happened.

**A1. New `tools/device_utter.sh` (in the repo, version controlled).**
Interface:
```
tools/device_utter.sh --device D --phrase "..." [--expect REGEX] [--settle 12]
tools/device_utter.sh --device D --batch phrases.tsv      # phrase<TAB>expected_regex
```
Required behaviour:
1. **Assert the foreground first.** `dumpsys activity activities | grep -m1 topResumedActivity`
   must contain `com.assistant`. Otherwise stop and print what is foreground. A delegated
   intent leaves Messages or Clock in front, and typing then goes to that app.
2. **Find controls from `uiautomator dump` every run** (EditText by class, Run by text).
   No hard-coded coordinates; the layout moves as the transcript grows.
3. **Clear the field with `input keycombination 113 29` (CTRL+A) then ONE
   `input keyevent 67`.** Never `KEYCODE_DEL` in a loop — it races the IME and eats the
   typed text. This was proven: `turn off airplane mode` sat in the field as `plane mode`.
4. **Type with `input text "${phrase// /%s}"`.** Never `%20`; `quote()` produces `%20`,
   which matches no rule and returns TIMEOUT for every phrase. Reject characters that
   `input text` cannot carry (`' " ; & ( ) < > \`) unless `--raw-escape` is passed.
5. **Close the IME with `input keyevent 4`** and assert
   `dumpsys input_method | grep mInputShown=false`. The keyboard covers the Run button,
   so a tap there re-runs whatever stale text was present.
6. **Re-dump and read the EditText `text` attribute. Compare it to the intended phrase.
   Any mismatch is a hard stop.** This is the only way to know what the app received.
7. **Do not clear the log buffer.** Take a device timestamp before the tap
   (`adb shell date '+%m-%d %H:%M:%S.000'`) and read with `adb logcat -d -T "$T0"`.
   This ends the `logcat -c`-before-read evidence loss and scopes each row to its own tap.
8. **Wait for a declared terminal line** (`IntentToolExecutor: exec`, `Tier 1 declined`,
   `ChatHandler`, `CommandResult`). No line within `--settle` is a **FAIL**, never an
   inherited result. A batch harness that used `tail -1` over the whole buffer made a
   silent no-op look like a pass.
9. **Print one line per phrase — `PASS|FAIL | phrase | matched line` — and exit non-zero
   if any row failed.**

**A2. New `tools/device_stage_bundle.sh`.** One command for the proven push recipe: park
other bundles into `files/hold`, push the chosen bundle into `files/models/`, `chmod 644`,
and compare the on-device `sha256sum` against the host. Stop on mismatch.

**A3. Test the harness itself.** A host test drives the harness against a fake `adb` that
replays recorded device state: IME open, wrong field contents, empty log. Without this the
harness is only a script someone can misuse, and the faults return.

**A4. Record these five faults in the harness header**, so a reader knows which assertion
exists for which past mistake.

### Part B — Finish the open work

**B1. Tier 2: give the pipeline a chat stage. (Largest user-visible gap.)**
The app cannot chat. `CommandPipeline.escalate()` ends at line 147 with
`return CommandResult.Escalated(...)` and nothing consumes that result. Gemma 3 already
loads and computes on the NPU (`init=36.27s prefill=566 tok/s decode=11.0 tok/s
ttft=0.32s`), and `LlmEngine.complete()` already exists for this.

- B1.1 Add `CommandResult.Chat(utterance, text)` and `OutcomeKind.Chat`. Handle it in
  `AssistantSessionViewModel` (around line 293) and `MainViewModel` (around line 140) so
  the answer is displayed and spoken.
- B1.2 Add `ChatHandler` in `:service:voiceinteraction`, shaped like `Tier1Handler`
  (`Outcome.Answered(text)` / `Outcome.Declined(reason)`), holding an `LlmEngine`.
  It must not import LiteRT-LM.
- B1.3 `CommandPipeline` takes `tier2: ChatHandler? = null`, calls it after Tier 1
  declines, and returns `CommandResult.Chat`. With no Tier 2 the result must stay
  `Escalated`, so Phase-2 behaviour is unchanged.
- B1.4 `AssistantApplication` builds it from `LlmEngines.forChat(...)` with
  `RoutingTier.CHAT_MODEL`. **Load it eagerly at startup.** At 36.27 s, a lazy load makes
  the first answer wait 36 s and a voice user will read that as a fault.
- B1.5 ⛔ **Correct a dropped parameter before anything else.** `LiteRtLmEngine.complete()`
  (line 132) accepts `maxOutputTokens` and never uses it. At 11 tok/s an uncapped
  generation runs for minutes. Find the real cap in `ConversationConfig`/`SamplerConfig`
  and prove it by measurement — generate until the cap, then time it.
- B1.6 `complete()` already uses `createConversation(ConversationConfig())`, so the library
  applies the model chat template. **Do not render the template by hand.**
- B1.7 Tests: `ChatHandler` declines when the engine is absent or not ready; returns text;
  the pipeline returns `Chat` after a Tier 1 decline and `Escalated` with no Tier 2; the
  view model displays and speaks it. Mutation-verify each.
- B1.8 Device gate with A1: ask something with no tool (`what is the capital of France`)
  and require a chat answer, not `Escalated`.

**B2. `silence my phone` returns `call:dial`. This one needs your decision.**
It is a tool-selection fault, not polarity, so no polarity rule corrects it. The phrase is
genuinely ambiguous between `setting.dnd{enabled=true}` and `device.volume{level=0}`.
Options: (a) Tier 0 rule to `setting.dnd`, which matches the corpus label and is the more
natural reading of the phrase; (b) a rule to `device.volume`; (c) leave it alone. I will
not guess a product decision.

**B3. Write the QAT trainer. (Blocked work, and lower priority than B1.)**
`qat_corpus_fixed.jsonl` (131 relabelled rows, 9.9%) is correct and inert, because no QAT
trainer exists on disk.
- B3.1 Write a FunctionGemma QAT trainer: fixed Hadamard rotation, fake-quantize per the
  recipe, train on the corrected corpus.
- B3.2 **Add the missing coverage.** The generator produced one wifi-off phrasing
  (`switch wifi off`). Relabelling without adding phrasings does not correct the observed
  failure. New rows are needed for the noun-last order on all four toggles, the article
  variant, and two or three unseen negative phrasings per tool.
- B3.3 Re-export, quantize, rank-2 surgery, AOT compile, pack, device gate.
- **Why it is not first:** with Tier 0 owning toggle polarity, the corpus defect now only
  affects phrasings Tier 0 does not match. That is a narrow residual, not a shipping fault.

**B4. Vocabulary trimming. Later still.** The table is 46% of the bundle; 262144 → 65536
gives roughly 140–160 MB. **Correct the old figure:** the earlier 104 MB assumed a second
copy of the table, which was never confirmed. Blocked on B3, because accuracy recovery
needs the trainer.

**B5. Keep §21 Step 4 closed as do-not-do.** Every gate on the shipped INT4 bundle has
produced one fault class, and it is a labelling fault.

### Check before this work begins
- `maxOutputTokens` is dropped by `complete()` (B1.5). Treat this as the first defect, not
  a detail.
- Tier 1 and Tier 2 will both hold an `Engine` at once. Measure peak memory before B1.8.
- The new harness must run the full §24 and §25 phrase set and reproduce the same results
  before it is trusted for anything else.

## 27. PART A COMPLETE — the harness is proven on the real device (2026-10-15)

### 27.1 The three-phrase proof, and the two original failures are closed
```
$ ./tools/device_utter.sh --device 38291FDJH008YC --phrase "switch wifi off" --relaunch
PASS | switch wifi off | IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=false)}   rc=0

$ ./tools/device_utter.sh --device 38291FDJH008YC --phrase "turn the wifi off" --relaunch
PASS | turn the wifi off | IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=false)}   rc=0

$ ./tools/device_utter.sh --device 38291FDJH008YC --phrase "turn wifi on" --relaunch
PASS | turn wifi on | IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=true)}        rc=0
```
`switch wifi off` and `turn the wifi off` were **both wrong on device** before the
Tier 0 rule correction (§25). Both are now correct, through the harness, with the
field contents asserted before submission and the log read from a device timestamp.

### 27.2 ⭐ A real behaviour the harness surfaced: the toggles open the Settings panel
Running `turn the wifi off` **without** `--relaunch` gave:
```
device_utter: foreground is not com.assistant:
  topResumedActivity=ActivityRecord{… com.android.settings/.panel.SettingsPanelActivity t197}
```
That is **correct harness behaviour**, not a fault — executing `network.wifi` really
does put the system Wi-Fi panel in front, so the next phrase would have been typed
into Settings. The harness refused instead of typing, which is precisely rule 1
earning its place. `--relaunch` then passed.
**This is also a product observation worth keeping:** saying "turn wifi off" leaves a
Settings panel covering the assistant. Recorded in the harness `--help` so nobody
re-diagnoses it as a harness fault.

### 27.3 Part A is closed
`tools/` now holds `device_utter.sh` (10 rules, rule 0 = device-connected check),
`ui_query.py`, `device_stage_bundle.sh`, `test_device_utter.sh` (**12/12 green**,
driven by a fake `adb` that honours `-T`), and `mutate_device_utter.py`
(**exit 0, 9/9 mutations caught**). Gradle suite unchanged at **244 / 0** — the shell
and python tools are deliberately outside `./gradlew test`, as their header says.

Three rounds of faults were found by running the thing rather than reasoning about it:
`centre()` producing nonsense coordinates since it was first written, a whitespace
split instead of a TAB split, a device timestamp that never reached the phone, an
unconditional BACK that popped our own activity, and a host check that passed only
because the bug it was testing for made the wrong answer accidentally right.

### 27.4 B1 may now begin
B1 (Tier 2 chat) was blocked on the harness. It is unblocked. The B1 spec in §26
stands, and **B1.5 comes first**: `LiteRtLmEngine.complete()` accepts
`maxOutputTokens` and never uses it — at 11 tok/s an uncapped generation runs for
minutes, so a chat stage that appears to hang is a real fault, not patience.

## 28. Tier 2 chat: wired, gated, and proven on the device (2026-10-15)

### 28.1 B1.5 first — a parameter that was accepted and ignored
`LiteRtLmEngine.complete()` took `maxOutputTokens` and never used it, because it built
`ConversationConfig()` with no arguments. `javap` on
`gradle/patched-libs/litertlm-0.18.0-classes.jar` identified the real cap:
**`ConversationConfig.maxOutputToken: Integer?`**. The two decoys are not it —
`EngineConfig.maxNumTokens` is the *context window*, and `SamplerConfig` has no token
field at all. Now `ConversationConfig(maxOutputToken = maxOutputTokens.coerceAtLeast(1))`.
**Why it mattered:** Gemma 3 decodes at **11.0 tok/s** on the Tensor G3, so each token
costs ~90 ms. 64 tokens ≈ 6 s, 128 ≈ 12 s, 256 ≈ 23 s, and *uncapped* runs until an end
token — minutes. An uncapped generation reads to the user as a dead app, not a slow one.

### 28.2 The new tier, shaped like the one that works
`ChatHandler` (`:service:voiceinteraction`) holds an `LlmEngine` and nothing else — it
**must not import `com.google.ai.edge.litertlm`**, which keeps the vendor library behind
the interface and makes the tier testable on a fake. `Outcome.Answered(text)` /
`Outcome.Declined(reason)` mirrors `Tier1Handler`. `answer()` never throws: it declines
on `!isReady`, a blank utterance, a native failure (rethrowing `CancellationException`,
which is not a model failure) and a blank reply. Default cap **128 tokens**, arithmetic
in the KDoc. Streaming is deliberately absent because `LlmEngine` has no streaming API.

`CommandResult.Chat(utterance, text)` is deliberately **not** `Handled`: nothing
executed, so there is no `ToolOutcome` and no `ResolvedIntent.Action`, and the UI must
not draw the "which rule fired" line. `CommandPipeline` gained `tier2: ChatHandler? = null`
and calls it after Tier 1 declines; with no Tier 2 the cascade still returns `Escalated`,
which is what preserved Phase-2 behaviour. `OutcomeKind.Chat` and the `exchangeFor`
branch render `tier = RoutingTier.CHAT_MODEL`, `trace = "tier 2 · chat · N chars"`.

`AssistantApplication.installTier2()` loads **eagerly at startup**, unlike Tier 1,
because Gemma 3 measures **11.15 s** to initialise on this device and a lazy load would
make the first voice question wait with no feedback. An `isReady` guard means a Tier 2
that loads but does not come up stays absent rather than becoming a mystery.

### 28.3 ⭐ THE FAULT THE GATE FOUND — Tier 1 hijacked every chat question
The first gate run reported **PASS on a false line**:
```
PASS | what is the capital of France | IntentToolExecutor: exec time.alarm.set {time=Text(value=24h)}
```
The default `TERMINAL_RE` contains `IntentToolExecutor: exec`, so *any* tool execution
satisfied it. **A chat gate must pin its oracle**: `--terminal 'Tier 2 answered'`.

What actually happened: Tier 0 declined correctly, Tier 1 was offered 6 tools
`for domains []`, and hallucinated `time.alarm.set` with **`time=24h`** — a value that
appears nowhere in the utterance; it was lifted from the alarm tool's own parameter
*description* in `Catalog.kt`. Because `Tier1Handler.Outcome.Action` is **terminal**,
Tier 2 was never consulted. One 270 M hallucination permanently shadows the chat model,
and the failure is silent: the assistant confidently sets an alarm instead of answering.

**There is no score, threshold or confidence test anywhere in the cascade.** Promotion is
a plain `when` on the sealed `ResolvedIntent`, decided entirely by which regex matched.
`Action` and `Clarify` are terminal; `Escalate(reason, domains)` is the *only* promoting
variant; `Unhandled` never reaches a model. Inside `escalate()` it is a `when` on each
tier's own `Outcome`.

### 28.4 The gate applied
`Tier1Handler.attempt` now declines on an empty domain set:
```kotlin
val domains = intent.domains
if (domains.isEmpty()) {
    return Outcome.Declined("router named no tool domain; Tier 1 has no mandate and Tier 2 answers")
}
val tools: List<ToolDefinition> = Catalog.domainsFor(domains)
```
`defaultSlice()` and `DEFAULT_DOMAINS` were deleted (grep confirmed zero other usages);
the `ToolDomain` import stays because a KDoc link still needs it. The replaced KDoc was
the fault: it argued that a no-hint escalation for a command the router rejected would be
wrong to refuse — true for commands, but a no-hint escalation is *also* what every chat
question looks like.

**Mutation verification, and two wrong attempts worth keeping:**
1. **`BUILD SUCCESSFUL in 1s` after a source change means the task was UP-TO-DATE, not
   green.** `--rerun-tasks` is mandatory when verifying a mutation.
2. **Neutering the gate is the wrong mutation.** `if (false) { return Declined }` still
   passes, because `Catalog.domainsFor(emptySet())` is empty and the *next* guard declines
   anyway — one early return merely swapped for another. The correct mutation restores the
   **actual pre-fix behaviour** (supply a broad slice when domains are empty). Then
   *both* new tests fail. They are non-vacuous.

### 28.5 ✅ THE GATE PASSES
```
$ ./tools/device_utter.sh --device 38291FDJH008YC \
    --phrase "what is the capital of France" --settle 60 --terminal 'Tier 2 answered'
PASS | what is the capital of France | ChatHandler: Tier 2 answered (31 chars, cap 128 tokens): The capital of France is Paris.
```
Because `--terminal` **replaces** the oracle set, no `IntentToolExecutor` line could have
produced this PASS — and no alarm line appears in the window. Tier 2 answers on the
Tensor NPU, and Tier 1 is never given the opportunity.

⚠️ **One harness race remains.** A `--relaunch` run typed into the **Nexus Launcher**'s
search field ("Search web and more") because the app lost foreground between rule 1 and
the typing. The harness **refused to submit** (rule 6) rather than sending the wrong
text — correct behaviour, and the fourth time that rule has caught a real fault — but the
fix belongs in the harness: rule 1's foreground assertion should be **re-asserted
immediately before typing**, not only at the start.

### 28.6 Test ledger
```
ChatHandlerTest                 9 tests  (5/5 mutations caught)
CommandPipelineTest            14 tests  (2/2 ordering + 2/2 domain-gate caught)
AssistantSessionViewModelTest    8 tests  (1/1 caught)
FULL SUITE                    262 tests / 0 failures   (244 before B1)
```
New files: `ChatHandler.kt`, `ChatHandlerTest.kt`, plus `Runtime.kt`, `AssistantApplication.kt`,
`AssistantSessionViewModel.kt`, `MainViewModel.kt`, `LiteRtLmEngine.kt`,
`Tier1Handler.kt` edits. `service/voiceinteraction/build.gradle.kts` gained
`testImplementation(libs.kotlinx.coroutines.test)`.

**Third time this project an assertion of mine was wrong and the code was right**: the
test expected `reason contains "ready"` when the real string is `"Tier 2 model not loaded"`.
Changed to `isEqualTo` — exact beats `contains`. When an assertion disagrees with the
code, first assume the assertion is wrong.

### 28.7 Still open
- **B2** Tier 0 rule `silence my phone` → `setting.dnd{enabled=true}` (approved, not written).
- **B3** QAT trainer does not exist on disk, so `qat_corpus_fixed.jsonl` (131 relabelled
  rows, 9.9%) is inert. It also needs *new* negative coverage, not just corrected labels.
- **B4** vocabulary trimming — blocked on B3.
- **Tier 1 option 2** — reject out-of-domain tool calls — not implemented; the domain gate
  covers the measured case, but a domain-bearing escalation can still mislead Tier 1.
- §21 Step 4 (sensitivity-based mixed precision) closed as do-not-do.

## 29. Plan: name recognition, the discarded `enabled`, and online capability (2026-10-15)

User directive, verbatim: *"we dont need to drop the offline model but if we want to ask the
assistant some thing like whats the weather like what will it do? also what if we ask it to search
something what happens then. i think you should review dicios codebase it is a mature open source
assistant app and we should copy anything that improves our apps local skill base aswell as online
search functionality. also go ahead with the pakistani name recognition fix."* then *"make a plan
prioritize what you think should be the ortder of implementation and then go ahead and implement"*.

**Standing constraint: `EXTRA_PREFER_OFFLINE = true` stays.** The user ruled out dropping the
offline model. Every step below must work offline.

### 29.0 What today happens, measured from source
- A **weather question**: no weather tool in the catalog, so Tier 0 declines, Tier 1 declines,
  and Tier 2 (Gemma 3) answers **from memory** — it guesses or refuses. No network is involved.
- A **search question**: the same, and worse — the manifest declares **only four** permissions
  (`MODIFY_AUDIO_SETTINGS` line 8, `com.android.alarm.permission.SET_ALARM` 28,
  `SCHEDULE_EXACT_ALARM` 29, `RECORD_AUDIO` 36). **There is no `INTERNET` permission**, so the
  app cannot reach any network at all, by design or otherwise. Verified on disk, not assumed.

### 29.1 What to take from Dicio — the shape, not the code
Dicio is **GPL-3.0**; this repo has **no LICENSE file**; Dicio has **no `VoiceInteractionService` /
`ROLE_ASSISTANT`**, which this app does have and which is what makes it the assistant rather than
an app. A fork therefore costs a licence obligation and the assistant role to gain two skills.

Worth taking, and it can be taken **without** forking:
1. **One matcher per capability, each declaring whether it needs a network.** That shape is
   better than one `AssistantRules.kt` with 65 rules in it, and it is the precondition for step 3.
2. **Two skills: search and weather.** Each is a network call plus a parse — hours, not days.

What **not** to take: lyrics, jokes, translation (little value here), and Dicio's whole skill set
is a poor trade, because **Dicio has no wifi, bluetooth, airplane, DND, brightness or volume** — it
does not cover what this app already does, so copying it replaces nothing.

### 29.2 The order, and why

**Step 1 — Pakistani-name recognition.** Smallest, offline, no new permission for the first two
parts, and it fixes a measured usability fault. Three parts, in this order:
- **1a. Locale from configuration, not hard-coded.** `SpeechInput.kt:133` sends
  `Locale.US.toLanguageTag()`. Pakistani names (romanised Urdu/Punjabi/Sindhi/Pashto) are not
  US-English vocabulary, so the acoustic model has no prior for them. This is the most likely
  single cause and the cheapest to fix.
- **1b. `EXTRA_MAX_RESULTS` 1 → 5** (`SpeechInput.kt:134`). Asking for alternatives costs nothing
  and is the precondition for 1c.
- **1c. Contacts fuzzy-match.** Needs `READ_CONTACTS` (a `normal` permission, runtime grant) and
  `CONTACTS` contract permission. Picks the closest contact name from the alternatives.

**Step 2 — the `settingsPanel()` bug that discards `enabled`.** `IntentToolExecutor.settingsPanel(toolId, call)`
**receives `call` and never reads it**, so `network.wifi {enabled:false}` and `{enabled:true}` both
open the same quick-settings panel, neither changes anything, and the tool reports success. This is
a silent wrong answer to a phrase the user will say often, so it ranks above the new features.
**No privileged permission can fix the radio** (verified against Dicio's manifest and our own), but
declaring `ACCESS_WIFI_STATE` (a `normal` permission) lets the tool **read** the state and report
honestly: either "already on, so I did nothing", or "I opened the panel; the switch is yours".

**Step 3 — online capability.** Largest, and last, because it is the only one that changes the
app's operating premise:
- 3a. Declare `INTERNET`. Without it nothing else is possible.
- 3b. One network layer (plain `HttpURLConnection`, no new dependency).
- 3c. Two skills — search (DuckDuckGo, as Dicio does) and weather.
- 3d. Route them through the cascade so a weather question stops being chat.

**Why this order.** Steps 1 and 2 are offline, carry no licence obligation, fix faults that are
*already measured*, and each is independently shippable. Step 3 is the only one that can be
deferred without leaving something broken on the device.

### 29.3 Explicitly not in this plan
- Dropping `EXTRA_PREFER_OFFLINE` — the user ruled it out.
- Forking Dicio — see §29.1; recommend against, and the user has not overridden that.
- **B3** (no FunctionGemma QAT trainer on disk) and **B4** (vocabulary trimming, blocked on B3)
  remain open and are not started by this plan.

## §30 — STT name fix, Device Owner research, and online API choice (2026-10-15)

### 30.0 What was built (§29 steps 1a–1c)
- **1a. Device locale instead of hard-coded `Locale.US`.** `SpeechInput` takes
  `recognizerLocale` defaulting to `defaultRecognizerLocale(context)`; `resolveLocale`
  falls back to `Locale.US` only on null/blank. 5 tests, 3 mutations caught.
- **1b. `EXTRA_MAX_RESULTS` 1 → 5** (`MAX_HYPOTHESES`). Fires `onAlternatives`
  only when more than one hypothesis exists.
- **1c. Two dead guards found by mutation, then deleted.** `NameMatcher`'s fuzzy
  tier scored 46 + lengthFactor, reaching the floor of 60 only at ~34 characters —
  no real name ever passed, so `MAX_EDIT_DISTANCE` was inert (M2 passed straight
  through). With the tier deleted, the `minimumScore` floor compared 100-or-80
  against 60 and was always true (M1 passed). Replaced with the live invariant
  `best?.takeIf { bestScore > 0 }`; `minimumScore` and `MINIMUM_SCORE` removed.
  The user's verbatim decision: "okay then delete for now if we need to we will replace".
  If matching is ever reinstated: Jaro-Winkler 0.80–0.90, NOT edit distance.
- **Wiring.** `NameMatcher.correct()` substitutes canonical contact spelling into
  the full utterance (never returns a bare name). `SpeechInput` gained
  `refine: (List<String>) -> String?` (runs before `onFinal`; blank can never
  erase a transcript) and `biasingStrings: () -> List<String>` feeding
  `EXTRA_BIASING_STRINGS` (API 33; device is 37, minSdk 33). The dead
  `onAlternatives` parameter was deleted. `AssistantSessionViewModel` holds
  contact names, queries the Contacts provider (`READ_CONTACTS` declared,
  runtime-requested), and wires both hooks. Suite **298 / 0** after this work.
- **Lesson.** A mutation that PASSES is the only reliable signal a guard cannot
  fire. Two safety tests passed for unrelated reasons (a "one-edit" pair that was
  0 edits after normalisation; milk→Mike is 2 edits, not 1).

### 30.1 Wi-Fi toggle: definitively impossible except via Device Owner
- `WifiManager.setWifiEnabled` docs: deprecated API 29; targeting Q+ it
  **always fails and returns false**. Exemptions: Device Owner, Profile Owner,
  system apps only.
- `DevicePolicyManager` source: writing `Settings.Global.WIFI_ON` has **no
  effect since API M**, and DPM has no `setWifiEnabled` at all.
- Device Owner enrolment (`adb shell dpm set-device-owner`) **refuses when any
  account exists** — the Pixel carries a Google account, so enrolment means
  remove-account → enrol → re-add. Reversible via `remove-active-admin`.
  The user chose to explore this route ("yes i want to explore Device Owner
  for a silent Wi-Fi toggle"). Phone was disconnected at research time, so
  enrolment itself is still untried.
- Dicio (`org.stypox.dicio`, GPL-3.0) confirms by omission: no
  `MODIFY_SETTINGS`/`WRITE_SECURE_SETTINGS`/`CHANGE_WIFI_STATE`, and no
  wifi/bluetooth/airplane/DND skill at all — only flashlight, which the platform
  exposes freely. Our `device.flashlight` → `setTorchMode` already draws the
  same line.

### 30.2 Online APIs chosen
- **Weather: Open-Meteo** — no key, no sign-up, plain JSON GET, CC-BY 4.0
  (attribution only, no copyleft on the app). Verified live against the API.
- **Search: browser / `ACTION_WEB_SEARCH` intent, no permission** —
  DuckDuckGo Instant Answer returned empty in testing (undocumented/unstable),
  so it is not a primary.
- Manifest still declares **no `INTERNET`**; that declaration is the first
  step of any online work and is not yet made.

## §31 — Device Owner path, search, and weather (2026-10-16, phone-free)

### 31.0 Device Owner (code done, enrolment waits on the phone)
- `AssistantDeviceAdminReceiver : DeviceAdminReceiver` (no callbacks) +
  `res/xml/device_admin.xml` + manifest `<receiver>` (non-exported,
  BIND_DEVICE_ADMIN, DEVICE_ADMIN_ENABLED filter); `ACCESS_WIFI_STATE` and
  `CHANGE_WIFI_STATE` declared (both normal).
- Pure `WifiControl.resolve(requested, isDeviceOwner)`: silent toggle only
  when enrolled AND a polarity is present — 4 tests, mutation-verified.
- `IntentToolExecutor.wifi(call)` reads `enabled`, toggles silently as DO,
  falls through to the settings panel on any failure; `network.wifi` left the
  `settingsPanel` group. Enrolment (`dpm set-device-owner`, refuses with
  accounts present) and the silent-toggle device test wait on the phone.

### 31.1 Search (done, tested, mutation-verified)
- `query.search` in Catalog (QUERY, one STRING param), `query/search` +
  `query/search-bare` rules (bare asks, never guesses), executor delegates
  `ACTION_WEB_SEARCH` + `SearchManager.QUERY`. No permission, no network code.
  3 golden + 2 executor tests, each mutation-verified.

### 31.2 Weather (done, tested, mutation-verified)
- Pure `WeatherClient`: Open-Meteo URL builder, `parse` (null unless a usable
  `current` block; unknown codes omitted, never guessed), `phrase` (speaks
  only present fields). 6 tests, mutation-verified. Executor failure chain:
  no location permission → no fix → network failure → unparseable → spoken
  phrase, each honest. `query.weather` + `query/weather` + `query/weather-bare`
  (bare answers directly — here-and-now needs no question).
- `INTERNET` (normal) + `ACCESS_COARSE_LOCATION` (dangerous, runtime-checked)
  declared; coarse deliberately, never fine.
- Full suite **316 / 0**. Still phone-blocked: weather live test, STT
  Pakistani-names test, DO enrolment.
