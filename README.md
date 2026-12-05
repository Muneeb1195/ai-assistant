# AI Assistant

An offline-first Android voice assistant built with Kotlin, Jetpack Compose (Material 3 Expressive), and a 2-tier architecture combining 38 deterministic zero-RAM tools with flexible on-device or remote LLM backends.

## Key Features

### 2-Tier Hybrid Architecture

- **Tier 0 — Deterministic NLU (0 MB LLM RAM):**
  - Two-stage intent parser (`Stage 0A` anchored rules + `Stage 0B` `NaturalIntentMatcher`) covering **38 built-in tools** (`Catalog.kt`).
  - Multi-turn `ConversationContext` for follow-ups and slot filling.
  - Built-in scientific `Calculator` + `EquationSolver`, `UnitConverter`, and `DateMathCalculator`.
  - Instant keyless `QuickWebClient` fallback and one-tap web search chips.
- **Unified AI Tier (`LlmEngine`):**
  1. **On-Device LiteRT-LM** (`litertlm-android:0.19.1`) running `.litertlm` models with automatic **NPU → GPU → CPU** accelerator selection and a 2k context-window rollover guard (`DEFAULT_MAX_NUM_TOKENS = 2048`, `SAFE_INPUT_BUDGET = 1480`).
  2. **Built-in Gemini Nano via Android AICore** (`mlkit:genai-prompt:1.0.0-beta5`) with near-zero APK overhead on supported devices.
  3. **BYO Remote / Local API** (`RemoteApiLlmEngine`) supporting OpenAI-compatible endpoints, Gemini API, or local Ollama servers.
- **Live Web Search Grounding:**
  - Optional keyless DuckDuckGo HTML Lite + Wikipedia grounding (`WebSearchClient` + `WebGroundingDecider`, toggleable in Settings) so small on-device models (e.g. 1B) can summarize up-to-date information.

### Smart Contact Resolution & ASR Biasing

- Persistent on-device `ContactIndex` indexing display names, nicknames, phonetic names, and ASR split-word matching.
- South Asian / Pakistani phonetic normalization (`phoneticKey`) with safe fuzzy-match confirmation (never silently messaging the wrong contact).
- Pakistani `03XX` → `923XX` WhatsApp E.164 phone number normalization.
- Speech recognition biasing via `EXTRA_ENABLE_BIASING_DEVICE_CONTEXT` and `EXTRA_BIASING_STRINGS`.

### Full Android System Assistant Integration

- `VoiceInteractionService` / `VoiceInteractionSession` (`ROLE_ASSISTANT` swipe-to-invoke overlay).
- Offline-first `SpeechRecognizer` input and sentence-chunked streaming TTS with HD/neural voice selection.
- Material 3 `1.5.0` Expressive UI.

## Module Architecture

| Module | Responsibility |
| --- | --- |
| `:app` | Compose UI, `MainViewModel`, `AssistantSessionCoordinator`, Settings, Models, and Drawer screens |
| `:core:model` | Domain models, `Catalog.kt` (38 tools + slot prompts/suggestions), shared contracts |
| `:core:common` | Utilities, `HttpFetcher`, `SpeechPorts`, shared helpers |
| `:core:designsystem` | Material 3 Expressive theme, typography, UI components |
| `:data:intent` | Tier 0 NLU (`AssistantRules`, `NaturalIntentMatcher`, `Calculator`, `EquationSolver`, `UnitConverter`, `DateMathCalculator`, `ConversationContext`) |
| `:data:tools` | Android tool executors (`TimeToolHandler`, `CommunicationToolHandler`, `QueryToolHandler`), `ContactIndex`, `ContactResolver`, `QuickWebClient`, `WebSearchClient` |
| `:service:llm` | `LlmEngine` abstraction, `LiteRtLmEngine`, `AiCoreLlmEngine`, `RemoteApiLlmEngine`, `WebGroundingDecider` |
| `:service:voiceinteraction` | Android `VoiceInteractionService` / `VoiceInteractionSession` overlay and `AssistantActivityDelegate` |

## Tech Stack

- **Language & Build:** Kotlin `2.4.21`, AGP `9.4.0`
- **Android SDK:** `minSdk = 33`, `targetSdk = 36`, `compileSdk = 37`
- **UI:** Jetpack Compose BOM `2026.09.00`, Material 3 `1.5.0` (Expressive)
- **On-Device & Remote AI:** LiteRT-LM `0.19.1`, ML Kit GenAI Prompt `1.0.0-beta5`, OpenAI/Gemini/Ollama compatible HTTP client
- **Persistence & Async:** DataStore Preferences `1.3.0`, Kotlinx Coroutines `1.11.0`, Kotlinx Serialization `1.11.0`
- **Testing:** JUnit 4, Google Truth `1.4.5`, Robolectric `4.16`

## Building, Testing & Installing

### Build Debug APK

```bash
./gradlew :app:assembleDebug
```

### Run Unit Tests (379 tests)

```bash
./gradlew :core:model:test :core:common:test :data:intent:test :data:tools:testDebugUnitTest :service:llm:testDebugUnitTest :service:voiceinteraction:testDebugUnitTest :app:testDebugUnitTest
```

### Install on Device

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To enable swipe-to-invoke / system assistant overlay on Android:
1. Open **Settings → Apps → Default apps → Digital assistant app** and select **AI Assistant**.
2. Note: On some Pixel/Android builds, `adb install -r` can unbind `ROLE_ASSISTANT`; if swipe-to-invoke stops triggering after an `adb install -r`, toggle the default Digital assistant app off and back on.
