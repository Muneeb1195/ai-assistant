package com.assistant.voiceinteraction.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.util.Locale

internal fun resolveLocale(device: Locale?): Locale = when {
    device == null -> Locale.US
    device.language.isNullOrBlank() -> Locale.US
    // A bare language is not a usable tag for the recogniser.
    else -> device
}

/** Why listening stopped. [message] is user-facing. */
enum class SpeechError {
    /** No recognizer on the device at all. */
    Unavailable,
    NoMicrophonePermission,
    NoMatch,
    Busy,
    Network,
    LanguageUnsupported,
    ServerDisconnected,
    Unknown;

    companion object {
        internal fun from(code: Int?): SpeechError = when (code) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> NoMicrophonePermission
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> Busy
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> NoMatch
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> Network
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            -> LanguageUnsupported
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> ServerDisconnected
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT, SpeechRecognizer.ERROR_CLIENT -> Unknown
            else -> Unknown
        }
    }

    val message: String
        get() = when (this) {
            Unavailable -> "This device has no speech recogniser"
            NoMicrophonePermission -> "I need the microphone"
            NoMatch -> "I didn't catch that"
            Busy -> "The recogniser is busy"
            Network -> "Speech recognition needs a connection — the offline model isn't installed"
            LanguageUnsupported -> "Speech recognition is not available in this language"
            ServerDisconnected -> "Speech service disconnected — try again"
            Unknown -> "Speech recognition failed"
        }
}

/**
 * Thin wrapper over [SpeechRecognizer] that does the two things the raw API
 * makes easy to get wrong.
 *
 * **Reuses one recognizer.** `SpeechRecognizer.createSpeechRecognizer` per
 * utterance is slow enough to be felt, and the system caps concurrent
 * recognizers, so a second `startListening` on a fresh instance fails with
 * `ERROR_RECOGNIZER_BUSY` about half the time.
 *
 * **Asks for the offline model.** [RecognizerIntent.EXTRA_PREFER_OFFLINE] is public
 * from API 30 (minSdk 33), so it's passed as the framework constant. Without it,
 * Google's recogniser happily sends audio to a server, which silently defeats the
 * whole offline-first premise. It's a *preference*, not a guarantee, so
 * [SpeechError.Network] is a real outcome we surface rather than hide.
 */
class SpeechInput(
    private val context: Context,
    /** Called with partial hypotheses as they arrive. */
    private val onPartial: (String) -> Unit,
    /** Called once with the final hypothesis. */
    private val onFinal: (String) -> Unit,
    /**
     * Corrects the recognised text before [onFinal] fires, or returns `null`
     * to keep the recogniser's own best hypothesis.
     *
     * This runs over **every** hypothesis the recogniser offered, best first —
     * not just the top one — so a caller that knows the user's contacts can
     * pick a lower-ranked hypothesis that names someone (see `NameMatcher`).
     * A caller without contacts ignores this entirely and [onFinal] receives
     * the single best hypothesis as before.
     */
    private val refine: (List<String>) -> String? = { null },
    /**
     * Names the recogniser should prefer, supplied fresh on every listen.
     *
     * These are passed as `RecognizerIntent.EXTRA_BIASING_STRINGS` (API 33+),
     * which biases recognition **before** any text is emitted — the primary
     * fix for misheard proper nouns. [refine] remains as the second line for
     * what biasing did not catch.
     */
    private val biasingStrings: () -> List<String> = { emptyList() },
    private val onError: (SpeechError) -> Unit,
    /** Lifecycle transitions, for the UI's listening indicator. */
    private val onListeningChanged: (Boolean) -> Unit = {},
    /** Live normalised microphone loudness (0f..1f) from `onRmsChanged`. */
    private val onVoiceLevel: (Float) -> Unit = {},
    /**
     * Language the recogniser is asked to use. Defaults to the device's own
     * locale — see [defaultRecognizerLocale] for why that is not `Locale.US`.
     */
    private val recognizerLocale: Locale = defaultRecognizerLocale(context),
) : SpeechInputPort {

    /**
     * The locale the current listen actually uses. Starts at [recognizerLocale]
     * and falls back to US English once per listen when the recogniser rejects
     * the device locale — see the retry in [Listener.onError].
     */
    private var activeLocale: Locale = recognizerLocale
    private var fellBackToUs = false
    private var retryPending = false

    private var recognizer: SpeechRecognizer? = null

    /**
     * True once the current listen has produced its result.
     *
     * SODA sits behind a `RemoteSpeechRecognitionService`, and the sequence
     * ends with a **second** `onEndOfSpeech` about 8 ms after the first. That
     * second one is the service noticing that [releaseRecognizer] has already
     * called `cancel()` + `destroy()` on a connection it is still using, so it
     * posts `ERROR_CLIENT` to the dying link — *after* `onResults` has already
     * delivered the transcript. Without this flag the UI reports a failure on
     * a turn that in fact succeeded.
     */
    private var resultDelivered = false

    override val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    /** Without this, [start] fails with [SpeechError.NoMicrophonePermission]. */
    override fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override fun start() {
        if (!hasMicPermission()) {
            onError(SpeechError.NoMicrophonePermission)
            return
        }
        if (!isAvailable) {
            onError(SpeechError.Unavailable)
            return
        }

        // Fresh listen: a trailing error from the previous one must not be
        // mistaken for a result this listen never produced. Each user-initiated
        // listen starts in the preferred locale again, so a phone whose language
        // the recogniser learns later is picked up without an app restart.
        resultDelivered = false
        fellBackToUs = false
        activeLocale = recognizerLocale
        retryPending = false

        beginListen()
    }

    /**
     * Builds a fresh recogniser and starts listening in [activeLocale].
     *
     * Split out of [start] because the language-fallback retry must keep the
     * fallen-back locale: going through [start] would reset [activeLocale] to
     * the device locale and retry in the language that just failed.
     */
    private fun beginListen() {
        // Tear down any recognizer that errored or finished, so we always start
        // from a clean one rather than re-listening on a dead instance.
        releaseRecognizer()
        // Bind to an explicit component rather than to the system default.
        // `createSpeechRecognizer(context)` resolves Settings.Secure
        // .recognition_service, which is unset on a device where we just took
        // the assistant role — every listen then fails with
        // ERROR_CANNOT_CHECK_SUPPORT before it starts. Resolving the target
        // ourselves also keeps us from binding to our own service.
        val target = context.bestDeviceRecognizer()
        val speechRecognizer = if (target != null) {
            SpeechRecognizer.createSpeechRecognizer(context, target)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        recognizer = speechRecognizer
        speechRecognizer.setRecognitionListener(Listener())

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLocale.toLanguageTag())
            // Ask for alternatives, not just the top one. The recogniser's own
            // confusion is where rare proper nouns live: it rarely mishears
            // "Ali" as *anything* else as often as it mishears "Bilal" as
            // "Billal" or "Waleed" as "Waled". With one result that
            // alternative is discarded inside the recogniser and never reaches
            // us, so the name is simply wrong. The alternatives are what
            // [refine] is for — a caller with a known set of names
            // (contacts) can pick the right one; a caller without it still
            // gets the best hypothesis, unchanged.
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_HYPOTHESES)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_ENABLE_BIASING_DEVICE_CONTEXT, true)
            // Biasing fixes spelling at the source: the recogniser prefers
            // these strings before it emits text. Cap at 100 for fast ASR IPC.
            biasingStrings()
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(MAX_BIASING_STRINGS)
                .toList()
                .takeIf { it.isNotEmpty() }
                ?.let { putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(it)) }
        }

        speechRecognizer.startListening(intent)
        onListeningChanged(true)
    }

    override fun stop() {
        retryPending = false
        recognizer?.stopListening()
        onVoiceLevel(0f)
        onListeningChanged(false)
    }

    /** Terminal. Call from onDestroy / onCleared. */
    override fun release() {
        retryPending = false
        releaseRecognizer()
        onVoiceLevel(0f)
        onListeningChanged(false)
    }

    private fun releaseRecognizer() {
        recognizer?.let {
            it.stopListening()
            it.cancel()
            it.destroy()
        }
        recognizer = null
    }

    private inner class Listener : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {
            Timber.tag(TAG).d("ready for speech")
            onListeningChanged(true)
        }

        override fun onBeginningOfSpeech() = onListeningChanged(true)

        override fun onRmsChanged(rmsdB: Float) {
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            onVoiceLevel(normalized)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            Timber.tag(TAG).d("end of speech")
            onVoiceLevel(0f)
            onListeningChanged(false)
        }

        override fun onError(error: Int) {
            Timber.tag(TAG).w("error %d", error)
            onVoiceLevel(0f)
            onListeningChanged(false)
            // A failed recognizer can't be restarted reliably; destroy it so the
            // next start() builds a fresh one.
            releaseRecognizer()
            // A trailing ERROR_CLIENT arrives after a result this listen
            // already delivered. Surfacing it would report a failure on a turn
            // that succeeded. Real errors still fire before any result.
            if (resultDelivered) return
            // The on-device recogniser may not ship the device locale
            // (measured: en-PK → ERROR_LANGUAGE_NOT_SUPPORTED from the AiAi
            // service, which killed every turn). Retry once in US English
            // rather than failing a turn the old hard-coded default served.
            // The flag makes this single-shot: if US English fails too, the
            // honest LanguageUnsupported error below is what the user hears.
            if (!fellBackToUs && activeLocale != Locale.US &&
                (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            ) {
                fellBackToUs = true
                activeLocale = Locale.US
                Timber.tag(TAG).i(
                    "locale %s unsupported, retrying in en-US",
                    recognizerLocale.toLanguageTag(),
                )
                // Delayed, not immediate. Retrying inside onError rebuilds
                // and restarts the recogniser ~1 ms after destroy(), and the
                // service drops the new connection with
                // ERROR_SERVER_DISCONNECTED (measured: 2 ms later on device).
                // The flag keeps this single-shot, and the pending flag lets
                // stop()/release() cancel a retry the user walked away from.
                retryPending = true
                Handler(Looper.getMainLooper()).postDelayed({
                    if (retryPending) {
                        retryPending = false
                        beginListen()
                    }
                }, RETRY_DELAY_MS)
                return
            }
            onError(SpeechError.from(error))
        }

        override fun onResults(results: Bundle?) {
            val all = results.hypotheses()
            val text = all.firstOrNull()
            onListeningChanged(false)
            if (text.isNullOrBlank()) {
                onError(SpeechError.NoMatch)
            } else {
                resultDelivered = true
                // A correction replaces the whole utterance, never a blank:
                // a blank "correction" would erase a good transcript.
                onFinal(refine(all)?.takeIf { it.isNotBlank() } ?: text)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults.bestHypothesis()
            if (!text.isNullOrBlank()) onPartial(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun Bundle?.bestHypothesis(): String? = this.hypotheses().firstOrNull()

    /** Every hypothesis, best first, blanks removed, order preserved. */
    private fun Bundle?.hypotheses(): List<String> =
        this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()

    companion object {
        private const val TAG = "SpeechIn"

        /**
         * How long the language-fallback retry waits before rebuilding the
         * recogniser. Retrying synchronously inside `onError` restarts ~1 ms
         * after `destroy()`, and the service drops the new connection with
         * `ERROR_SERVER_DISCONNECTED` about 2 ms later (measured on device).
         */
        internal const val RETRY_DELAY_MS = 400L

        /**
         * How many hypotheses to ask the recogniser for.
         *
         * Five is Google's own recommendation for `EXTRA_MAX_RESULTS` and is
         * enough to contain the plausible readings of a name without inflating
         * the result bundle.
         */
        const val MAX_HYPOTHESES = 5

        /** Maximum number of biasing strings passed to Google ASR over IPC. */
        const val MAX_BIASING_STRINGS = 100

        /**
         * The language to ask for, derived from the device rather than fixed.
         *
         * ⛔ This used to be `Locale.US`, hard-coded, and that was a measured
         * fault: the assistant reliably misheard Pakistani names. The cause is
         * not that US English is *worse* at hearing — it is that the recogniser
         * selects a language model by locale, and US English carries no prior at
         * all for romanised Urdu, Punjabi, Sindhi or Pashto names, so it has to
         * fall back on English words. A phone set to English (Pakistan) reports
         * `en-PK` and gets a model that knows the names.
         *
         * Using the device locale rather than hard-coding `en-PK` also means the
         * fix is right for every other user, and it follows the phone when the
         * user changes language.
         *
         * The fallback to `en-US` is only reached if the device reports a blank
         * language, which some builds do before first-run setup.
         */
        fun defaultRecognizerLocale(context: Context): Locale {
            val device = runCatching { context.resources.configuration.locales[0] }
                .getOrNull()
            return resolveLocale(device)
        }
    }
}
