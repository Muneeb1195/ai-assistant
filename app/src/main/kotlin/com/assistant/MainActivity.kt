package com.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.assistant.designsystem.theme.AssistantTheme
import com.assistant.ui.MainScreen
import com.assistant.ui.ModelsScreen
import com.assistant.ui.SettingsScreen
import timber.log.Timber

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) viewModel.toggleMic()
        }

    private val modelFilePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) viewModel.importLocalModel(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            AssistantTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()

                val pending = state.pendingIntent
                LaunchedEffect(pending?.id) {
                    if (pending != null) launchDelegated(pending.intent)
                }

                AnimatedContent(
                    targetState = state.destination,
                    transitionSpec = {
                        val forward = targetState != AppDestination.HOME
                        if (forward) {
                            (slideInHorizontally { it / 6 } + fadeIn()) togetherWith
                                (slideOutHorizontally { -it / 6 } + fadeOut())
                        } else {
                            (slideInHorizontally { -it / 6 } + fadeIn()) togetherWith
                                (slideOutHorizontally { it / 6 } + fadeOut())
                        }
                    },
                    label = "app-destination",
                ) { dest ->
                    when (dest) {
                        AppDestination.HOME -> MainScreen(
                            state = state,
                            onEnableAssistant = ::requestAssistantRole,
                            onOpenModels = { viewModel.navigate(AppDestination.MODELS) },
                            onOpenSettings = { viewModel.navigate(AppDestination.SETTINGS) },
                            onNewChat = viewModel::newConversation,
                            onSelectThread = viewModel::openConversation,
                            onDeleteThread = viewModel::deleteConversation,
                            onMic = ::onMicClicked,
                            onSubmit = viewModel::submit,
                            onStop = viewModel::cancelGeneration,
                            onSpeak = viewModel::speak,
                        )

                        AppDestination.MODELS -> ModelsScreen(
                            state = state,
                            onBack = { viewModel.navigate(AppDestination.HOME) },
                            onSelectProvider = viewModel::selectProvider,
                            onImportModel = { modelFilePicker.launch(arrayOf("*/*")) },
                            onDownloadCatalog = viewModel::downloadCatalogModel,
                            onCancelTransfer = viewModel::cancelTransfer,
                            onSelectLocalModel = viewModel::selectLocalModel,
                            onDeleteLocalModel = viewModel::deleteLocalModel,
                            onSetAccelerator = viewModel::setLocalAccelerator,
                            onRefreshAiCore = viewModel::refreshAiCoreStatus,
                            onDownloadAiCore = viewModel::downloadAiCore,
                            onSaveRemote = viewModel::saveRemoteConfig,
                        )

                        AppDestination.SETTINGS -> SettingsScreen(
                            state = state,
                            onBack = { viewModel.navigate(AppDestination.HOME) },
                            onEnableAssistant = ::requestAssistantRole,
                            onTryOverlay = ::openSession,
                            onOpenModels = { viewModel.navigate(AppDestination.MODELS) },
                            onAutoSpeakChange = viewModel::setAutoSpeak,
                            onSpeechRateChange = viewModel::setSpeechRate,
                            onAllowOnlineVoicesChange = viewModel::setAllowOnlineVoices,
                            onSelectVoice = viewModel::selectVoice,
                            onPreviewVoice = viewModel::previewVoice,
                            onDevTracesChange = viewModel::setShowDeveloperTraces,
                            onPrewarmChange = viewModel::setPrewarmModel,
                            onBenchmark = viewModel::benchmarkModel,
                        )
                    }
                }
            }
        }

        viewModel.refreshRole()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshRole()
    }

    override fun onStop() {
        viewModel.stopListening()
        super.onStop()
    }

    private fun onMicClicked() {
        if (viewModel.hasMicPermission()) {
            viewModel.toggleMic()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Kept internal for [MainActivityTest]. */
    internal fun requestAssistantRole() {
        startActivity(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun launchDelegated(intent: Intent) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Timber.tag(TAG).w("no handler for delegated intent", e)
        } catch (e: SecurityException) {
            Timber.tag(TAG).w("not permitted to start ${intent.action}", e)
        } finally {
            viewModel.consumePendingIntent()
        }
    }

    private fun openSession() {
        startActivity(Intent(this, com.assistant.voiceinteraction.AssistantActivity::class.java))
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
