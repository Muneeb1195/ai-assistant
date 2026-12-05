package com.assistant.llm.config

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.assistant.llm.LocalAcceleratorPreference
import com.assistant.llm.RemoteApiConfig
import com.assistant.llm.RemoteApiPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.assistantSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "assistant_ai_settings",
)

enum class AiProvider(val displayName: String, val subtitle: String) {
    TIER0_ONLY(
        displayName = "Tier 0 Only",
        subtitle = "Instant offline commands · 0 MB AI RAM",
    ),
    LOCAL_LITERT(
        displayName = "On-Device GPU (LiteRT-LM)",
        subtitle = "Run any .litertlm model locally on your GPU",
    ),
    AICORE_NANO(
        displayName = "Built-in Gemini Nano",
        subtitle = "Zero-download system AI via Android AICore",
    ),
    REMOTE_API(
        displayName = "Custom API (BYO)",
        subtitle = "OpenAI-compatible, Gemini API, or local Ollama",
    ),
}

data class AssistantSettings(
    val provider: AiProvider = AiProvider.TIER0_ONLY,
    val localModelPath: String? = null,
    val localAccelerator: LocalAcceleratorPreference = LocalAcceleratorPreference.AUTO_GPU,
    val remotePreset: RemoteApiPreset = RemoteApiPreset.OPENAI_COMPATIBLE,
    val remoteBaseUrl: String = RemoteApiPreset.OPENAI_COMPATIBLE.defaultBaseUrl,
    val remoteApiKey: String = "",
    val remoteModel: String = RemoteApiPreset.OPENAI_COMPATIBLE.defaultModel,
    val autoSpeakReplies: Boolean = true,
    val speechRate: Float = 1.0f,
    val preferredVoiceName: String? = null,
    val allowOnlineVoices: Boolean = true,
    val showDeveloperTraces: Boolean = false,
    val prewarmModelOnLaunch: Boolean = false,
    val webGroundingEnabled: Boolean = true,
    val hasPromptedPermissions: Boolean = false,
) {
    fun toRemoteApiConfig(): RemoteApiConfig = RemoteApiConfig(
        preset = remotePreset,
        baseUrl = remoteBaseUrl.ifBlank { remotePreset.defaultBaseUrl },
        apiKey = remoteApiKey,
        model = remoteModel.ifBlank { remotePreset.defaultModel },
    )
}

/** Persistent user settings for AI backends, voice preferences, and developer mode. */
class AiSettingsStore(context: Context) {

    private val dataStore = context.applicationContext.assistantSettingsDataStore

    val settings: Flow<AssistantSettings> = dataStore.data.map { prefs ->
        val provider = prefs[KEY_PROVIDER]
            ?.let { runCatching { AiProvider.valueOf(it) }.getOrNull() }
            ?: AiProvider.TIER0_ONLY
        val accelerator = prefs[KEY_LOCAL_ACCELERATOR]
            ?.let { runCatching { LocalAcceleratorPreference.valueOf(it) }.getOrNull() }
            ?: LocalAcceleratorPreference.AUTO_GPU
        val preset = prefs[KEY_REMOTE_PRESET]
            ?.let { runCatching { RemoteApiPreset.valueOf(it) }.getOrNull() }
            ?: RemoteApiPreset.OPENAI_COMPATIBLE
        AssistantSettings(
            provider = provider,
            localModelPath = prefs[KEY_LOCAL_MODEL_PATH]?.takeIf { it.isNotBlank() },
            localAccelerator = accelerator,
            remotePreset = preset,
            remoteBaseUrl = prefs[KEY_REMOTE_BASE_URL] ?: preset.defaultBaseUrl,
            remoteApiKey = prefs[KEY_REMOTE_API_KEY] ?: "",
            remoteModel = prefs[KEY_REMOTE_MODEL] ?: preset.defaultModel,
            autoSpeakReplies = prefs[KEY_AUTO_SPEAK] ?: true,
            speechRate = (prefs[KEY_SPEECH_RATE] ?: 1.0f).coerceIn(0.6f, 1.8f),
            preferredVoiceName = prefs[KEY_PREFERRED_VOICE]?.takeIf { it.isNotBlank() },
            allowOnlineVoices = prefs[KEY_ALLOW_ONLINE_VOICES] ?: true,
            showDeveloperTraces = prefs[KEY_DEV_TRACES] ?: false,
            prewarmModelOnLaunch = prefs[KEY_PREWARM] ?: false,
            webGroundingEnabled = prefs[KEY_WEB_GROUNDING] ?: true,
            hasPromptedPermissions = prefs[KEY_PROMPTED_PERMISSIONS] ?: false,
        )
    }

    suspend fun current(): AssistantSettings = settings.first()

    suspend fun setProvider(provider: AiProvider) {
        dataStore.edit { it[KEY_PROVIDER] = provider.name }
    }

    suspend fun setLocalModel(path: String?) {
        dataStore.edit { prefs ->
            if (path.isNullOrBlank()) prefs.remove(KEY_LOCAL_MODEL_PATH)
            else prefs[KEY_LOCAL_MODEL_PATH] = path
        }
    }

    suspend fun setLocalAccelerator(pref: LocalAcceleratorPreference) {
        dataStore.edit { it[KEY_LOCAL_ACCELERATOR] = pref.name }
    }

    suspend fun setRemoteConfig(
        preset: RemoteApiPreset,
        baseUrl: String,
        apiKey: String,
        model: String,
    ) {
        dataStore.edit { prefs ->
            prefs[KEY_REMOTE_PRESET] = preset.name
            prefs[KEY_REMOTE_BASE_URL] = baseUrl.trim()
            prefs[KEY_REMOTE_API_KEY] = apiKey.trim()
            prefs[KEY_REMOTE_MODEL] = model.trim()
        }
    }

    suspend fun setAutoSpeak(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_SPEAK] = enabled }
    }

    suspend fun setSpeechRate(rate: Float) {
        dataStore.edit { it[KEY_SPEECH_RATE] = rate.coerceIn(0.6f, 1.8f) }
    }

    suspend fun setPreferredVoice(voiceName: String?) {
        dataStore.edit { prefs ->
            if (voiceName.isNullOrBlank()) prefs.remove(KEY_PREFERRED_VOICE)
            else prefs[KEY_PREFERRED_VOICE] = voiceName
        }
    }

    suspend fun setAllowOnlineVoices(enabled: Boolean) {
        dataStore.edit { it[KEY_ALLOW_ONLINE_VOICES] = enabled }
    }

    suspend fun setShowDeveloperTraces(enabled: Boolean) {
        dataStore.edit { it[KEY_DEV_TRACES] = enabled }
    }

    suspend fun setPrewarmModel(enabled: Boolean) {
        dataStore.edit { it[KEY_PREWARM] = enabled }
    }

    suspend fun setWebGrounding(enabled: Boolean) {
        dataStore.edit { it[KEY_WEB_GROUNDING] = enabled }
    }

    suspend fun setHasPromptedPermissions(prompted: Boolean) {
        dataStore.edit { it[KEY_PROMPTED_PERMISSIONS] = prompted }
    }

    private companion object {
        val KEY_PROVIDER = stringPreferencesKey("ai_provider")
        val KEY_LOCAL_MODEL_PATH = stringPreferencesKey("local_model_path")
        val KEY_LOCAL_ACCELERATOR = stringPreferencesKey("local_accelerator")
        val KEY_REMOTE_PRESET = stringPreferencesKey("remote_preset")
        val KEY_REMOTE_BASE_URL = stringPreferencesKey("remote_base_url")
        val KEY_REMOTE_API_KEY = stringPreferencesKey("remote_api_key")
        val KEY_REMOTE_MODEL = stringPreferencesKey("remote_model")
        val KEY_AUTO_SPEAK = booleanPreferencesKey("auto_speak_replies")
        val KEY_SPEECH_RATE = floatPreferencesKey("speech_rate")
        val KEY_PREFERRED_VOICE = stringPreferencesKey("preferred_voice_name")
        val KEY_ALLOW_ONLINE_VOICES = booleanPreferencesKey("allow_online_voices")
        val KEY_DEV_TRACES = booleanPreferencesKey("show_developer_traces")
        val KEY_PREWARM = booleanPreferencesKey("prewarm_model_on_launch")
        val KEY_WEB_GROUNDING = booleanPreferencesKey("web_grounding_enabled")
        val KEY_PROMPTED_PERMISSIONS = booleanPreferencesKey("has_prompted_permissions")
    }
}
