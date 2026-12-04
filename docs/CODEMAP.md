# Code Map

`com.assistant` · Android AI assistant · offline-first voice assistant on the Tensor G3.

Repo is **not** a git repo. Source = **90 Kotlin files** across **9 Gradle modules**.
Build outputs, `.gradle`, `.kotlin`, `build/`, and scratch are not part of the source.
Native libs in `service/llm/src/main/jniLibs/arm64-v8a/` (19 `.so`) and `gradle/patched-libs/` **are** source and must not be deleted.

---

## 1. Architecture in one screen

Three-tier cascade. Tier 0 first, then Tier 1, then Tier 2. `:app` **never** imports LiteRT-LM; `LlmEngines` is the only factory. `AssistantRuntime` is process-wide; `CommandPipeline` is the cascade.

```
utterance
   │
   ▼
┌─────────────────────────────────────────────────────────────┐
│ TIER 0  com.assistant.intent  (pure Kotlin/JVM, no Android) │
│   NormalizedText → IntentResolver → regex RoutingRules      │
│   ~80 rules; Catalog of 25 tools / ToolDomains              │
│   ResolvedIntent: Action | Clarify | Escalate | Unhandled   │
└───────────────┬─────────────────────────────────────────────┘
                │ Escalate(domains)
                ▼
┌─────────────────────────────────────────────────────────────┐
│ TIER 1  com.assistant.voiceinteraction.pipeline.Tier1Handler│
│   FunctionGemma 270M int4-HR QAT, NPU (LiteRT-LM 0.18.0)    │
│   tool-schema slice ≤ DEFAULT_MAX_TOOLS=6; KV=1024          │
│   emits <start_function_call>call:t{k:v}<end_function_call> │
│   FunctionCallParser; automaticToolCalling=false            │
│   Outcome.Action (terminal) | Outcome.Declined → Tier 2     │
└───────────────┬─────────────────────────────────────────────┘
                │ Declined
                ▼
┌─────────────────────────────────────────────────────────────┐
│ TIER 2  ChatHandler + LlmEngine                             │
│   Gemma 3 1B-IT G3 AOT, NPU; plain chat, no tools           │
│   ConversationConfig.maxOutputToken; DEFAULT_MAX_OUTPUT=128 │
│   Outcome.Answered → CommandResult.Chat | Declined →        │
│   CommandResult.Escalated                                   │
└─────────────────────────────────────────────────────────────┘

CommandResult (core.model): Handled | NeedsInput | Chat | Escalated | Ignored
```

No score/threshold promotion. Promotion is a plain `when` over the sealed
`ResolvedIntent`. Only `Escalate` promotes. `Action`/`Clarify` terminal.
`Unhandled` never reaches a model. Domain gate: empty `domains` → Tier 1 declines.
`Catalog.domainsFor(domains)` builds the slice; out-of-domain guard is unreachable
and intentionally not present.

---

## 2. Modules

| Module | Type | Purpose | Must not |
|---|---|---|---|
| `:core:common` | Kotlin/JVM | `Clock`, `Calculator` (deterministic arithmetic) | import Android |
| `:core:model` | Kotlin/JVM | `ToolCall`, `Arg`, `ToolOutcome`, `ResolvedIntent`, `RoutingTier`, `ToolDomain`, `ToolResult`, `CommandResult` (in intent? see §3) | import Android |
| `:core:designsystem` | Android | M3E theme: `AssistantTheme`, `MaterialExpressiveTheme`, `MotionScheme.expressive`, Material You dynamic color, `AssistantTypography`, fixed fallback schemes | — |
| `:data:intent` | Kotlin/JVM | `IntentResolver`, `AssistantRules`, `RoutingRule`, `Catalog`, `ToolDefinition`, `ParamSpec`, `ArgExtractor`, slots `TimeParser`/`DurationParser`, `NormalizedText` | import Android |
| `:data:tools` | Android | `IntentToolExecutor`, `WeatherClient`, `WifiControl`, `AssistantDeviceAdminReceiver`, `ToolOutcome` impls | import LiteRT-LM |
| `:service:llm` | Android | `LlmEngine`, `LiteRtLmEngine`, `LlmEngines`, `TierModelResolver`, `ModelCatalog`, `BenchmarkRunner`, `FunctionCallParser`, `RoutingTier`, `ModelDownloader`(removed), 19 native libs, patched jars | leak LiteRT-LM to `:app` |
| `:service:voiceinteraction` | Android | `AssistantVoiceInteractionService`, `AssistantSessionService`, `AssistantSession`, `AssistantActivity`, `CommandPipeline`, `Tier1Handler`, `ChatHandler`, `AssistantRuntime`, `AssistantApplication`(in :app), `AssistantRecognitionService`, `SpeechInput`, `SpeechOutput`, `SpeechFormatter`, `VoicePicker`, `NameMatcher`, `ForegroundGate`, `AssistantUiState`, `AssistantSessionViewModel`, `AssistantSessionScreen`, `ForegroundGate` | re-introduce CPU/GPU for the G3 bundle |
| `:app` | Android | `AssistantApplication`, `MainActivity`, `MainScreen`, `MainViewModel`, `AssistantDeviceAdminReceiver`(app side), `proguard-rules.pro`, manifest | import LiteRT-LM |
| `:tools` | Gradle | `device_utter.sh`, `ui_query.py`, `device_stage_bundle.sh`, `test_device_utter.sh`, `mutate_device_utter.py`, `tensor-npu-build` | — |

`service/llm` artifacts: `gradle/patched-libs/litertlm-0.18.0-classes.jar` +
`...-npu.aar`, consumed via `files()`. `:app` uses `LlmEngines`, never LiteRT-LM.

---

## 3. `CommandResult` / `Outcome` / `ResolvedIntent`

**`com.assistant.model.CommandResult`** (in `:service:voiceinteraction` source? — it is
`com.assistant.model`, `:core:model`): `Handled(utterance, call, outcome, tier, ruleId, confidence)`
· `NeedsInput(utterance, intent, question)` · **`Chat(utterance, text)`** (nothing executed; UI must NOT show "which rule fired")
· `Escalated(utterance, intent, reason)` · `Ignored(utterance, reason)`.

**`Tier1Handler.Outcome`**: `Action(ToolCall)` · `Declined(reason)`.
**`ChatHandler.Outcome`**: `Answered(text)` · `Declined(reason)`.
**`ResolvedIntent`**: `Action(call, tier, ruleId, confidence)` · `Clarify(partial, missing, tier, ruleId)`
· `Escalate(reason, domains: Set<ToolDomain>)` · `Unhandled(reason)`.
**`ToolOutcome`**: `Done` · `Delegate` · `Failed` · `NotImplemented`.
**`Arg`**: `Text` · `Bool` · `Number` · `Time` · `Duration` · `AppName` · `StringList`.

---

## 4. `:data:intent` — Tier 0 (pure Kotlin/JVM)

```
IntentResolver → NormalizedText → ordered List<RoutingRule> (priority) → ResolvedIntent
Catalog (object): ~80 rules built by private funs + companion lists
RoutingRule(id, regex, toolId, priority, extract: (NormalizedText, MatchResult)->RuleOutcome)
RuleOutcome: Filled(args, confidence) | incomplete(missing) | noArgs(confidence)
```

Catalogued tools (25). Keep `CatalogTest` exact count pin in sync when adding.

- **TIME**: `time.alarm.set`, `time.timer.set`, `time.reminder.add`
- **QUERY**: `query.time`(place), `query.date`(place), `query.battery`, `query.weather`(place),
  `query.search`, `query.calculate`, …
- **MESSAGE**: `message.sms`, `message.whatsapp`
- **CALL**: `call.dial`
- **NAVIGATION**: `navigation.start`
- **MEDIA**: `media.play`, `media.pause`, `device.flashlight`
- **CONNECTIVITY**: `network.wifi`, `network.bluetooth`, `network.airplane`, `setting.dnd`
- **DEVICE**: `device.volume`, `device.brightness`, `screen.summarize`, …

`setting.dnd` is `CONNECTIVITY` (there is no `ToolDomain.SETTINGS`).
Rule `setting/dnd/silence`: `^(?:please\s+)?silence\s+(?:my|the)\s+phone$` → `setting.dnd{enabled=true}`.
Alarm permission: `com.android.alarm.permission.SET_ALARM` (NOT `android.permission.SET_ALARM`).
`ToolSchemaTest` schema bound ~1750 for 25 tools (runtime sends ≤6-tool slices).

---

## 5. `:service:llm` — models

```
LlmEngine (interface): isReady; complete(prompt, maxOutputTokens=256); callTools(prompt, tools); close()
LlmEngines (object): forTier1(), forChat(), forBenchmark(), withBackend()
   acceleratorOnly=true + Tensor G3 → Backend.NPU directly (skip CPU; no GPU path)
LiteRtLmEngine: implements LlmEngine; wraps com.google.ai.edge.litertlm.*
   complete(): createConversation(ConversationConfig(maxOutputToken=...))
   callTools(): automaticToolCalling=false → raw text → FunctionCallParser
RoutingTier: TIER0_DETERMINISTIC | FUNCTION_CALLING | CHAT_MODEL
Backend (LiteRT-LM 0.18): CPU(threadCount) | GPU | NPU(nativeLibraryDir) | GOOGLE_TENSOR  (no nnapi)
```

**Bundles (staged in app `files/models/`, not in repo):**
- Tier 1 `functiongemma_qat_hr_emb_i4_Tensor_G3.litertlm` 292,664,168 B (270M int4-HR QAT, AOT G3).
- Tier 2 `Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm` 874,631,968 B (Gemma 3 1B-IT G3 AOT, shipping).

**Native (`service/llm/src/main/jniLibs/arm64-v8a/`, 19 libs, must keep):**
`liblitertlm_jni.so`, `libLiteRtDispatch_GoogleTensor.so` (**pristine** sha256
`9151598c41284d00fb9649e94af7fd7417045ea0963b7a4615642fe1bf382e00`, do NOT patch),
`libedgetpu_litert.so`, `libedgetpu_util.so`, `libedgetpu_client.google.so`,
`com.google.edgetpu_*`, `libdl_android.so`, `libbase.so`, `libbinder*.so`, `libfmq.so`,
`libcutils.so`, `libutils.so`, `libc++.so`, `libvndksupport.so`, `libhwbinder`(via set)…
**NEVER ship `ld-android.so`.** `libdl_android.so` has `DT_NEEDED ld-android.so` removed (patchelf).
Vendor `libedgetpu_litert.so` was a dead stub; real `libedgetpu_util.so` provides `thr*@@VERS_1.0`.
Both edgetpu names needed. Linker namespace → ship in jniLibs.

**Patched jars (`gradle/patched-libs/`, must keep):** `litertlm-0.18.0-classes.jar`,
`litertlm-android-0.18.0-npu.aar` (published AAR lacks Google Tensor NPU backend).

`BenchmarkRunner`: tries every backend to measure (this is why CPU/GPU attempts appear ONLY on the
benchmark screen; the real path goes straight to NPU). `GetProfileSummary` UNIMPLEMENTED for NPU.

**NPU root-cause record (see `docs/RESEARCH.md` + `RESEARCH-full.md`):** a 1-byte patch at offset
47236 flipped `edgetpu_use_tpu_tachyon` `1→0`, forcing modern SouthBound → `getEdgeTpuFd` → vendor
`error code -8`. Reverting to the **pristine** dispatch lib restores the legacy Tachyon path, which
never calls `getEdgeTpuFd`. NOT an app-allowlist wall.

---

## 6. `:service:voiceinteraction`

**Assistant role (real, not faked):**
`AssistantVoiceInteractionService : VoiceInteractionService` (`BIND_VOICE_INTERACTION`,
`android.voice_interaction` meta-data; `ROLE_ASSISTANT`), `AssistantSessionService`,
`AssistantSession`, `AssistantActivity` (`exported=false`, session→activity for keyboard/permission/lifecycle),
`AssistantRecognitionService : RecognitionService` (`exported=true`, `BIND_RECOGNITION_SERVICE`,
resolves another installed recognizer, avoids recursion into itself, prefers Google, explicit component).

**Cascade wiring:** `CommandPipeline(tier1: ()->Tier1Handler?, tier2: ()->ChatHandler?, executor, …)`
(providers, re-read per turn; released models can't go stale). Seams in `escalate()`.
`AssistantRuntime` `@Volatile` holders; `installTier1/2`, `releaseModels()` (close both, keep paths),
`ensureModels()` (idempotent, single-flight). `AssistantApplication` (in `:app`) `bootScope`
**Dispatchers.IO**, concurrent Tier1+Tier2 load (`async/await`), `ActivityLifecycleCallbacks`
foreground counter + `ForegroundGate` (clamp ≥0 + 60 s grace) → background offload BOTH, reload on
return. `CommandPipeline` built in `AssistantSessionViewModel` + `MainViewModel`. `tier1` read at
construction hazard documented. Tier 1 still works with Tier 2 absent.

**Tier1Handler**: needs `Clock`, `ResolvedIntent`, slice `Catalog.domainsFor(domains).take(6)`;
`Arg.Bool` reading `boolOr`; `ToolResult.UnknownTool→Declined`; `CancellationException` rethrown.
**ChatHandler**: `DEFAULT_MAX_OUTPUT_TOKENS=128` (NPU decode ~11 tok/s ⇒ ~90 ms/token);
no tool calling; no streaming; rethrows cancellation; blank→decline.
**ForegroundGate**: pure, injected clock; `RELEASE_GRACE_MS=60_000`.

---

## 7. Speech (`:service:voiceinteraction.speech`)

**`SpeechInput`** (STT, `android.speech.SpeechRecognizer`, on-device):
`EXTRA_LANGUAGE=recognizerLocale` (device locale, NOT hardcoded `Locale.US`; `resolveLocale`
null/blank→`Locale.US`); `EXTRA_PREFER_OFFLINE=true` **keep**; `EXTRA_MAX_RESULTS=5`;
`EXTRA_BIASING_STRINGS` (contacts, `READ_CONTACTS`); `MAX_HYPOTHESES=5`;
single-shot retry: `ERROR_LANGUAGE_NOT_SUPPORTED(12)`/`ERROR_LANGUAGE_UNAVAILABLE(13)`
→ fallback `en-US` after 400 ms (`beginListen`, no restart, no loop);
`ERROR_SERVER_DISCONNECTED(11)`→`SpeechError.ServerDisconnected`; `ERROR_CLIENT`→`Unknown`;
trailing `ERROR_CLIENT` guard `resultDelivered`; `SpeechError.Network` honest; `refine`
runs before `onFinal`, blank can't erase transcript; `stop()/release()` cancel retry.
`AssistantSessionViewModel` builds contacts (`ReadContacts`, cap 200, `NameMatcher.correct`).

**`NameMatcher`** (pure): verbatim-only scoring `SCORE_WHOLE_UTTERANCE=100`,
`SCORE_WORD_RUN=80`, gate `best?.takeIf{bestScore>0}`; fuzzy tier **deleted** (proven inert);
Jaro-Winkler 0.80–0.90 if ever reinstated; canonical substitution keeps sentence;
`correct(hypotheses)`. Silence > wrong name. `capContactNames`.

**`SpeechOutput`** (TTS, `android.speech.tts.TextToSpeech`, Google TTS):
speaks `SpeechFormatter.spoken(text)`; **display keeps markdown**; `VoicePicker`
offline-only best `device→en-PK→en-IN→en-GB→en-US`, `!isNetworkConnectionRequired`,
highest quality; logs all installed voices; `setVoice`; no en-PK measured on Pixel;
`stop()`, `release()`, drop-before-ready, `QUEUE_FLUSH`.
**`SpeechFormatter`** (pure): strip markdown/emoji/quotes/URLs/fenced code; bold/italic/backticks;
links→text; units→words (`km/h`, `°C`→degrees Celsius, `%`, `&`, bullets, arrows); headings/
bullets→sentence ends; structure→pauses; whitespace collapse; empty→don't speak; no SSML on-device.
**`VoicePicker`** (pure).

---

## 8. `:data:tools` — `IntentToolExecutor`

Dispatch `when(id)`. `ToolOutcome.Delegate` vs `Done` vs `Failed`/`NotImplemented`.
- `time.alarm.set`→`ACTION_SET_ALARM` `EXTRA_SKIP_UI`, `com.android.alarm.permission.SET_ALARM`,
  `SCHEDULE_EXACT_ALARM`, `launchDelegated` catches `SecurityException`+`ActivityNotFoundException`.
- `network.wifi`→`wifi()` reads `enabled` (was discarded); `WifiControl.resolve`; silent toggle
  ONLY if Device Owner; else settings panel; `ACCESS_WIFI_STATE`+`CHANGE_WIFI_STATE`.
- `setting.dnd`,`network.bluetooth`,`network.airplane`,`device.volume`,`device.brightness`,
  `media.play`,`notification.read`,`screen.summarize`,`time.reminder.add`→`settingsPanel`.
- `device.flashlight`→`CameraManager.setTorchMode` (no permission). `app.open`. `call.dial`.
  `navigation.start`. `message.sms`. `message.whatsapp`.
- `query.time`/`query.date`→device or `place`→geocode→`ZoneId`, spoken city.
- `query.weather`→Open-Meteo + `ACCESS_COARSE_LOCATION` (never fine); `place`→geocoding-api
  (`geocoding-api.open-meteo.com`), keyless CC-BY-4.0; honest failure; `WeatherClient`.
- `query.search`→`ACTION_WEB_SEARCH`+`SearchManager.QUERY`; no permission; browser does online.
- `query.calculate`→`Calculator` (`:core:common`, deterministic, no model); `DivideByZero`/`Invalid`.
**Gemma/Tier-2 chat model has NO web access**; `INTERNET` is for app-issued calls, not the model.

**Wi-Fi Device Owner:** `AssistantDeviceAdminReceiver : DeviceAdminReceiver`;
`res/xml/device_admin.xml`; `dpm set-device-owner` (refuses with accounts; reversible
`remove-active-admin`); `WifiManager.setWifiEnabled` no-op Q+ except DO/PO/system;
`DevicePolicyManager` `WIFI_ON` no effect since API M; no DPM `setWifiEnabled`. Keep panel fallback.

---

## 9. `:app`

`AssistantApplication` (composition root; NOT Hilt; `AssistantRuntime` in voiceinteraction;
models off app main thread; `FilesModelDir`; `LocalPropertyReader`; `OptIn`). `MainActivity`
(lifecycle-aware `collectAsStateWithLifecycle`; `ADJUST_RESIZE`). `MainScreen`
(M3E `Scaffold`+`TopAppBar`, `LoadingIndicator`, expressive shapes; Engine card; benchmark).
`AssistantSessionScreen` (bottom sheet overlay; `WaveformBars`; `CommandBar`; `Surface`;
`navigationBarsPadding`; auto-scroll; `OutlinedTextField`; `FilledIconButton`).
`AssistantSessionViewModel`, `MainViewModel`. `app/proguard-rules.pro`. `Theme.Assistant`.

**Manifest permissions (keep correct names):** `RECORD_AUDIO`, `READ_CONTACTS`,
`ACCESS_COARSE_LOCATION`, `INTERNET`, `MODIFY_AUDIO_SETTINGS`, `com.android.alarm.permission.SET_ALARM`,
`SCHEDULE_EXACT_ALARM`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `POST_NOTIFICATIONS`,
`BIND_VOICE_INTERACTION`, `BIND_DEVICE_ADMIN`, `BIND_RECOGNITION_SERVICE`. `minSdk=33`.
`android.permission.SET_ALARM` does NOT exist.

**M3E:** material3 `1.5.0-beta01` pinned ahead of BOM (`composeBom` 2026.09.00); `MaterialExpressiveTheme`;
`MotionScheme.expressive()`; `ExperimentalMaterial3ExpressiveApi`; Material You dynamic color
(`dynamicLightColorScheme`/`dynamicDarkColorScheme`, `dynamicColor` flag, fixed fallback);
`LoadingIndicator`, expressive button/icon `shapes`, `ButtonDefaults`, custom spring mic orb;
`material3` pin recorded. **Not** stable-1.4 expressive (internal).

---

## 10. `:tools` (harness)

`device_utter.sh` (foreground assert incl. `ResumedActivity`, `FLAG_ACTIVITY_NEW_TASK`,
`ADJUST_RESIZE`, keyboard dismiss, exact-text verify, `T0` `-T`, `TERMINAL_RE`,
**`--terminal 'Tier 2 answered'`** pin for chat; `--relaunch`; `--settle`; `--show-raw`;
**read RAW, never keyword-grep**; never truncate `uiautomator` with `head`; `centre()` validated;
screen-asleep `KEYCODE_WAKEUP`; `PID=$($P ... )` spaces). `ui_query.py`.
`device_stage_bundle.sh`. `test_device_utter.sh`. `mutate_device_utter.py`. `tensor-npu-build`.
`device_utter.sh` host tests + mutation. Use `adb ... run-as`. Reconnect = `adb devices`.

---

## 11. Build & test facts (Pixel 8 / Tensor G3, stock Pixel OS, NOT git)

- `minSdk=33`, `targetSdk=36`(37 device). Gradle 9.8.1, Kotlin, Compose.
- `:data:intent` is **pure Kotlin/JVM**: `./gradlew :data:intent:test --rerun-tasks`
  (no `testDebugUnitTest`/`compileDebugKotlin` there). Others: `:name:testDebugUnitTest`.
- **`--rerun-tasks` mandatory when verifying a mutation**; confirm test-results XML timestamp;
  cached `BUILD SUCCESSFUL in 1s` verifies nothing. `./gradlew test` full suite ~300+/0.
- `app` APK **R8 minify+shrink** (`isMinifyEnabled`, `isShrinkResources`, `proguard-rules.pro`,
  unsigned release; debug signed). `OkHttp` removed; platform `HttpURLConnection`; kotlinx-serialization.
- **`:app` never imports LiteRT-LM.** `LlmEngines` only. Keep `LlmEngine` boundary.
- `local.properties` `sdk.dir`. `ANDROID_HOME`. Stepped cleanup keeps `jniLibs`+`patched-libs`.

---

## 12. Preserve vs cleanup

**KEEP (code/research/structure; irreversible, not a git repo):**
all `*.kt`, `*.kts`, `gradle/libs.versions.toml`, `settings.gradle.kts`, `gradlew*`, `gradle/wrapper`,
`app/proguard-rules.pro`, `app/src/main/AndroidManifest.xml`, `service/.../AndroidManifest.xml`,
resources `res/`, `service/llm/src/main/jniLibs/**` (19 `.so`, pristine dispatch),
`gradle/patched-libs/**`, `tools/**`, `docs/**`, `app/src/test`, module `src/test`.
**DO NOT delete `ld-android.so`-patched `libdl_android.so`, `libedgetpu_util.so`, or the pristine
`libLiteRtDispatch_GoogleTensor.so`.**
**RESEARCH KEEP:** `docs/RESEARCH.md`, `docs/RESEARCH-full.md` (verbatim plan §1–§31+).
**CLEANUP (everything else related; not user content inside project):**
`build/`, `app/build`, `<module>/build`, `.gradle`, `.kotlin`, scratch. Repo has no `.git`.
**NOT inside project / not deleted by repo cleanup.** (Any external removal must preserve research +
code artifacts first; nothing irreplaceable removed.)

---

## 13. Research pointers

`docs/RESEARCH-full.md` = full verbatim plan. `docs/RESEARCH.md` = synthesized digest.
Historical memory in `memory` MCP (not files). No CLI `tweeter-*` (different project).
