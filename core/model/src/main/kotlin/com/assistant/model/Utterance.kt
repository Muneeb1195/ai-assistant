package com.assistant.model

/**
 * The input to the router. Text in, so ASR stays an upstream concern.
 *
 * Structuring this as a sealed type rather than a bare `String` is what makes
 * the Phase 1 test suite read like a specification: each fixture is an
 * utterance plus whatever context a test wants to simulate.
 */
@kotlinx.serialization.Serializable
sealed interface Utterance {
    val text: String

    /** A fresh user utterance with no prior context. */
    @kotlinx.serialization.Serializable
    data class Fresh(
        override val text: String,
        /** ASR confidence, when the recognizer supplied one. */
        val asrConfidence: Float = 1.0f,
    ) : Utterance

    /**
     * A continuation of an in-flight session, e.g. the answer to
     * "what should the message say?".
     */
    @kotlinx.serialization.Serializable
    data class FollowUp(
        override val text: String,
        val sessionId: String,
    ) : Utterance
}
