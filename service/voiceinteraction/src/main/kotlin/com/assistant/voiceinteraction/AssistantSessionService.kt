package com.assistant.voiceinteraction

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * Factory for one session per assist activation.
 *
 * Runs in the app process on purpose. A session-per-process would isolate a
 * crash in the assistant from the launcher, and that becomes worth paying for in
 * Phase 5 when the hotword detector runs continuously — but it also splits
 * [AssistantRuntime] state across processes, so it waits until there's something
 * to isolate.
 */
class AssistantSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        AssistantSession(this)
}
