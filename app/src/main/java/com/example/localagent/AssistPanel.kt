package com.example.localagent

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * どの画面の上にも出せる入力欄。画面の切り替えを伴わない1枚のウィンドウなので、
 * 出入りの動きと背景の暗転は、OSがキーボードなどに使う標準のアニメーションがそのまま受け持つ。
 * すべてメインスレッドから呼ぶ。
 */
class AssistPanel(private val service: AccessibilityService) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private var window: PanelWindow? = null

    val isShowing: Boolean get() = window != null

    fun show() {
        if (window != null) return
        val created = PanelWindow(service, ::hide)
        val app = service.application as AgentApplication
        val chat = app.chat
        val since = chat.state.value.items.lastOrNull()?.id ?: 0L
        val openApp = {
            service.startActivity(MainActivity.intent(service))
            hide()
        }
        created.content.setContent {
            AgentTheme {
                val state by chat.state.collectAsStateWithLifecycle()
                // 画面を操作し始めたら、下のアプリが見えるように閉じる。ようすと停止は上の小さな表示が受け持つ
                val operating = state.items.any { it is ChatItem.Run && it.running && it.id > since }
                LaunchedEffect(operating) { if (operating) hide() }
                AssistSheet(
                    state = state,
                    since = since,
                    actions = ChatActions(
                        onSend = { text, ask -> chat.send(text, ask, bringToFront = { bringToFront(app, openApp) }) },
                        onStop = { chat.stop("アシスタント画面の停止ボタン") },
                        onNewChat = {},
                        onOpenSettings = openApp,
                        onOpenModels = openApp,
                        onGrant = { openApp() },
                        onRetry = chat::retry,
                    ),
                    onOpenApp = openApp,
                    onDismiss = ::hide,
                )
            }
        }
        window = created
        windowManager.addView(created, layoutParams())
    }

    /** 取り除くだけで、出るときと対になるOSのアニメーションで下がって消える。 */
    fun hide() {
        val current = window ?: return
        window = null
        windowManager.removeView(current)
    }

    /** Gemini Nanoは自分のアプリが前にあるときしか答えられないので、会話の画面を開いてから考える。 */
    private suspend fun bringToFront(app: AgentApplication, openApp: () -> Unit) {
        withContext(Dispatchers.Main) { openApp() }
        withTimeoutOrNull(OPEN_WAIT_MS) { while (!app.isInForeground) delay(50) }
    }

    private fun layoutParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM
        title = "Local Agent"
        dimAmount = 0.32f
        windowAnimations = android.R.style.Animation_InputMethod
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        // キーボードと一緒に毎フレーム動かすため、余白はOSに任せず Compose が受け取る
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private companion object {
        const val OPEN_WAIT_MS = 4_000L
    }
}

/** Activityの外でComposeを動かすための土台。戻る操作で閉じる。 */
private class PanelWindow(
    service: AccessibilityService,
    private val onBack: () -> Unit,
) : FrameLayout(service), SavedStateRegistryOwner {

    val content = ComposeView(service)
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private var unregisterBack: () -> Unit = {}

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    init {
        savedStateController.performRestore(null)
        setViewTreeLifecycleOwner(this)
        setViewTreeSavedStateRegistryOwner(this)
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    override fun onAttachedToWindow() {
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerBack()
    }

    override fun onDetachedFromWindow() {
        unregisterBack()
        unregisterBack = {}
        super.onDetachedFromWindow()
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun registerBack() {
        val dispatcher = findOnBackInvokedDispatcher() ?: return
        val callback = OnBackInvokedCallback { onBack() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        unregisterBack = { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/** 下に浮かぶ1枚。入力欄はアプリと同じ部品で、返事と操作のようすもここに出る。 */
@Composable
private fun AssistSheet(
    state: ChatUiState,
    since: Long,
    actions: ChatActions,
    onOpenApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf(Ask.AUTO) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) {
        if (windowFocused) {
            focus.requestFocus()
            // 端末が忙しいと、入力欄の準備より先に頼んでしまい無視されることがある。出ていれば何も起きない
            repeat(3) {
                keyboard?.show()
                delay(200)
            }
        }
    }
    // 開いてからのやりとりだけを見せる。続きはアプリで見られる
    val items = state.items.filter { it.id > since }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "閉じる",
                    onClick = onDismiss,
                ),
        )
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().navigationBarsPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(
                items.isNotEmpty(),
                enter = fadeIn() + expandVertically(settle(), expandFrom = Alignment.Bottom),
                exit = fadeOut() + shrinkVertically(settle(), shrinkTowards = Alignment.Bottom),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    shape = RoundedCornerShape(30.dp),
                    color = MaterialTheme.colorScheme.background,
                    shadowElevation = 10.dp,
                ) { Replies(items, actions, onOpenApp) }
            }
            Composer(
                draft = draft,
                onDraftChange = { draft = it },
                ask = ask,
                onAskChange = { ask = it },
                busy = state.busy,
                onSend = {
                    actions.onSend(draft, ask)
                    draft = ""
                },
                onStop = actions.onStop,
                focus = focus,
            )
        }
    }
}

@Composable
private fun Replies(items: List<ChatItem>, actions: ChatActions, onOpenApp: () -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(scroll.maxValue) { scroll.animateScrollTo(scroll.maxValue) }
    Column(Modifier.animateContentSize(settle()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(
            Modifier.heightIn(max = 340.dp).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items.forEach { item ->
                when (item) {
                    is ChatItem.User -> UserBubble(item.text)
                    is ChatItem.Answer -> AnswerText(item, showCopy = false)
                    is ChatItem.Changed -> ChangedLine(item)
                    is ChatItem.Run -> RunCard(item, actions.onStop)
                    is ChatItem.Missing -> MissingCard(item, ready = false, actions)
                }
            }
        }
        Pressable(onOpenApp) {
            Text(
                "アプリで続ける",
                Modifier.padding(vertical = 10.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
