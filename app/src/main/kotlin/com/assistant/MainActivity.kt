package com.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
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

    private var lastPermissionRetryUtterance: String? = null
    private var lastRequestedPermission: String? = null
    private var requestedInitialPermissions = false

    private val initialPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            viewModel.markInitialPermissionsPrompted()
            viewModel.refreshContacts()
        }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                viewModel.toggleMic()
            } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                openAppSettings()
            }
        }

    private val toolPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val retry = lastPermissionRetryUtterance
            val perm = lastRequestedPermission
            lastPermissionRetryUtterance = null
            lastRequestedPermission = null
            viewModel.consumePendingPermission(granted = granted, retryUtterance = retry)
            if (granted && perm == Manifest.permission.READ_CONTACTS) {
                viewModel.refreshContacts()
            }
            if (!granted && perm != null && !shouldShowRequestPermissionRationale(perm)) {
                openAppSettings()
            }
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

                BackHandler(enabled = state.canNavigateBack) {
                    viewModel.navigateBack()
                }

                val pending = state.pendingIntent
                LaunchedEffect(pending?.id) {
                    if (pending != null) launchDelegated(pending.intent)
                }

                val permReq = state.pendingPermission
                LaunchedEffect(permReq?.id) {
                    if (permReq != null) {
                        lastRequestedPermission = permReq.permission
                        lastPermissionRetryUtterance = permReq.retryUtterance
                        toolPermission.launch(permReq.permission)
                    }
                }

                LaunchedEffect(state.settings.hasPromptedPermissions) {
                    if (!state.settings.hasPromptedPermissions && !requestedInitialPermissions) {
                        requestedInitialPermissions = true
                        val missing = CORE_PERMISSIONS.filter {
                            ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED
                        }
                        if (missing.isNotEmpty()) {
                            initialPermissions.launch(missing.toTypedArray())
                        } else {
                            viewModel.markInitialPermissionsPrompted()
                        }
                    }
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
                            onBack = { viewModel.navigateBack() },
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
                            onBack = { viewModel.navigateBack() },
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
        viewModel.refreshContacts()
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
            if (intent.action == Intent.ACTION_WEB_SEARCH) {
                val query = intent.getStringExtra(android.app.SearchManager.QUERY)
                if (!query.isNullOrBlank()) {
                    val fallback = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(fallback) }
                }
            }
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

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", packageName, null)),
        )
    }

    private companion object {
        const val TAG = "MainActivity"
        val CORE_PERMISSIONS = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }
}
