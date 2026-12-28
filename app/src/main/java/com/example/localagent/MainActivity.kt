package com.example.localagent

import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var access by mutableStateOf<Set<Access>>(emptySet())
    private var models by mutableStateOf<List<ModelFile>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as AgentApplication
        val chat = app.chat
        val loop = app.loopManager
        val settings = AgentSettings(this)
        setContent {
            AgentTheme {
                val state by chat.state.collectAsStateWithLifecycle()
                val loopState by loop.state.collectAsStateWithLifecycle()
                val service by AgentAccessibilityService.connected.collectAsStateWithLifecycle()
                var draft by rememberSaveable { mutableStateOf("") }
                var ask by rememberSaveable { mutableStateOf(Ask.AUTO) }
                var mode by rememberSaveable { mutableStateOf(settings.mode) }
                var modelPath by rememberSaveable { mutableStateOf(settings.modelPath) }
                fun currentSetup(result: String? = null) = settings.provider.let {
                    OnlineSetup(it, settings.onlineModel(it), app.keys.has(it), app.keys.isRejected(it), result = result)
                }
                var online by remember { mutableStateOf(currentSetup()) }
                // 会話の中でキーが断られたときも、設定と案内に出す
                LaunchedEffect(state.busy) { if (!online.checking) online = currentSetup(online.result) }
                var checking by remember { mutableStateOf<Job?>(null) }
                fun refreshOnline() {
                    checking?.cancel()
                    online = currentSetup()
                }
                fun checkOnline() {
                    checking?.cancel()
                    online = currentSetup().copy(checking = true)
                    checking = lifecycleScope.launch {
                        val result = try {
                            withContext(Dispatchers.Default) { app.online.check() }
                        } catch (e: LlmUnavailableException) {
                            e.message
                        }
                        online = currentSetup(result)
                    }
                }
                val allowed = if (service != null) access + Access.CONTROL else access - Access.CONTROL

                var startAtModel by rememberSaveable { mutableStateOf(false) }

                TwoLayers(
                    front = { close ->
                        SettingsScreen(
                            mode = mode,
                            localMode = settings.localMode,
                            online = online,
                            models = models,
                            selectedModel = modelPath,
                            access = allowed,
                            logs = loopState.logs,
                            startAtModel = startAtModel,
                            actions = SettingsActions(
                                onBack = close,
                                onModeChange = {
                                    mode = it
                                    settings.mode = it
                                    if (it != ModelMode.ONLINE) settings.localMode = it
                                },
                                onModelSelect = {
                                    modelPath = it
                                    settings.modelPath = it
                                },
                                online = OnlineActions(
                                    onProvider = {
                                        settings.provider = it
                                        refreshOnline()
                                    },
                                    onModel = {
                                        settings.setOnlineModel(settings.provider, it)
                                        refreshOnline()
                                    },
                                    onOpenKeyPage = { open(Intent(Intent.ACTION_VIEW, settings.provider.keyPage.toUri())) },
                                    onSaveKey = { typed ->
                                        val saved = KeyVault.tidy(typed)?.let { app.keys.save(settings.provider, it) } ?: false
                                        if (saved) checkOnline()
                                        saved
                                    },
                                    onDeleteKey = {
                                        app.keys.delete(settings.provider)
                                        refreshOnline()
                                    },
                                    onCheck = ::checkOnline,
                                ),
                                onOpenAccess = ::openAccess,
                                onOpenAppInfo = {
                                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()))
                                },
                                onClearLogs = loop::clearLogs,
                                onReset = {
                                    settings.clear()
                                    app.keys.clear()
                                    refreshOnline()
                                    draft = ""
                                    ask = Ask.AUTO
                                    mode = settings.mode
                                    modelPath = settings.modelPath
                                    lifecycleScope.launch {
                                        chat.clear()
                                        loop.reset()
                                    }
                                    close()
                                },
                            ),
                        )
                    },
                    back = { openSettings ->
                        ChatScreen(
                            state = state,
                            draft = draft,
                            onDraftChange = { draft = it },
                            ask = ask,
                            onAskChange = { ask = it },
                            onlineModel = online.model.label.takeIf { mode == ModelMode.ONLINE },
                            granted = { need ->
                                when (need) {
                                    Need.ACCESSIBILITY -> Access.CONTROL in allowed
                                    Need.WRITE_SETTINGS -> Access.WRITE in allowed
                                    Need.POLICY -> Access.POLICY in allowed
                                    Need.MODEL -> models.isNotEmpty()
                                    Need.ONLINE_KEY -> online.hasKey && !online.rejected
                                    Need.MODEL_FAILED -> false
                                }
                            },
                            actions = ChatActions(
                                onSend = { text, how -> chat.send(text, how) },
                                onStop = { chat.stop("アプリの停止ボタン") },
                                onNewChat = { lifecycleScope.launch { chat.clear() } },
                                onOpenSettings = {
                                    startAtModel = false
                                    openSettings()
                                },
                                onOpenModels = {
                                    startAtModel = true
                                    openSettings()
                                },
                                onGrant = { need ->
                                    when (need) {
                                        Need.ACCESSIBILITY -> openAccess(Access.CONTROL)
                                        Need.WRITE_SETTINGS -> openAccess(Access.WRITE)
                                        Need.POLICY -> openAccess(Access.POLICY)
                                        Need.MODEL, Need.MODEL_FAILED, Need.ONLINE_KEY -> {
                                            startAtModel = true
                                            openSettings()
                                        }
                                    }
                                },
                                onRetry = chat::retry,
                            ),
                        )
                    },
                )
            }
        }
    }

    /** 設定画面から戻ったときに、許可とモデルの一覧を読み直す。 */
    override fun onStart() {
        super.onStart()
        // 呼び出しパネルを出したままアプリを開いたとき、入力欄が2つ重ならないようにする
        AgentAccessibilityService.connected.value?.closeAssistPanel()
    }

    override fun onResume() {
        super.onResume()
        access = buildSet {
            if (Settings.System.canWrite(this@MainActivity)) add(Access.WRITE)
            if (getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted) add(Access.POLICY)
            if (Environment.isExternalStorageManager()) add(Access.FILES)
            if (getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)) add(Access.ASSISTANT)
        }
        lifecycleScope.launch {
            models = withContext(Dispatchers.IO) { ModelCatalog.find(applicationContext) }
        }
    }

    private fun packageUri(): Uri = Uri.fromParts("package", packageName, null)

    private fun openAccess(item: Access) {
        // 自分のアプリの欄を直接開けないときは、一覧を開く
        val screens = when (item) {
            Access.CONTROL -> listOf(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Access.WRITE -> listOf(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, packageUri()),
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS),
            )

            Access.POLICY -> listOf(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            Access.FILES -> listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri()),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            )

            // アシスタントはアプリから直接は頼めない決まりなので、選ぶ画面を開く
            Access.ASSISTANT -> listOf(
                Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            )
        }
        screens.any(::open)
    }

    private fun open(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }

    companion object {
        /** 呼び出しパネルから、同じ会話の続きを開く。 */
        fun intent(context: Context): Intent =
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/**
 * 奥に会話、手前に設定。設定は右からすべり込み、奥は少し下がる。
 * 戻るジェスチャーの間は指の位置に合わせて動き、離すとそこから続きを動く。
 */
@Composable
private fun TwoLayers(
    front: @Composable (close: () -> Unit) -> Unit,
    back: @Composable (open: () -> Unit) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val shown = remember { Animatable(if (open) 1f else 0f) }
    val pull = remember { Animatable(0f) }
    val visible by remember { derivedStateOf { open || shown.value > 0.001f } }
    val scope = rememberCoroutineScope()
    fun move(to: Boolean) {
        open = to
        scope.launch { shown.animateTo(if (to) 1f else 0f, settle()) }
        scope.launch { pull.animateTo(0f, settle()) }
    }
    PredictiveBackHandler(enabled = open) { progress ->
        try {
            progress.collect { pull.snapTo(it.progress) }
            move(false)
        } catch (e: CancellationException) {
            scope.launch { pull.animateTo(0f, settle()) }
            throw e
        }
    }
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                val depth = shown.value * (1f - pull.value * 0.4f)
                translationX = -size.width * 0.18f * depth
                alpha = 1f - 0.45f * depth
            },
        ) { back { move(true) } }
        if (visible) {
            Surface(
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    val scale = 1f - pull.value * 0.08f
                    scaleX = scale
                    scaleY = scale
                    translationX = size.width * (1f - shown.value) + pull.value * 28.dp.toPx()
                    shape = RoundedCornerShape((28 * (pull.value + (1f - shown.value)).coerceIn(0f, 1f)).dp)
                    clip = true
                },
                color = MaterialTheme.colorScheme.background,
            ) { front { move(false) } }
        }
    }
}
