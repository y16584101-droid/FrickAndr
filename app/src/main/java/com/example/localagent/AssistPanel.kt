package com.example.localagent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import java.io.File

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
        created.content.setContent {
            AgentTheme {
                val state by app.loopManager.state.collectAsStateWithLifecycle()
                AssistSheet(
                    state = state,
                    onRun = { goal -> run(app, goal) },
                    onStop = { app.loopManager.stop("アシスタント画面の停止ボタン") },
                    onOpenApp = {
                        service.startActivity(
                            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                        hide()
                    },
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

    private fun run(app: AgentApplication, goal: String) {
        val settings = AgentSettings(service)
        val path = settings.modelPath?.takeIf { File(it).isFile }
        if (app.loopManager.start(goal, settings.mode, path, service as AgentDevice)) hide()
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

@Composable
private fun AssistSheet(
    state: AgentUiState,
    onRun: (String) -> Unit,
    onStop: () -> Unit,
    onOpenApp: () -> Unit,
    onDismiss: () -> Unit,
) {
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
        Surface(
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .imePadding()
                    .animateContentSize()
                    .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.running) Running(state, onStop) else GoalEntry(onRun, onOpenApp)
            }
        }
    }
}

@Composable
private fun GoalEntry(onRun: (String) -> Unit, onOpenApp: () -> Unit) {
    var goal by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) {
        if (windowFocused) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    Text("何をしますか？", style = MaterialTheme.typography.titleLarge)
    OutlinedTextField(
        value = goal,
        onValueChange = { goal = it },
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text("例: Wi-Fiをオフにして") },
        maxLines = 4,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { if (goal.isNotBlank()) onRun(goal) }),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = onOpenApp, modifier = Modifier.heightIn(min = 48.dp)) { Text("アプリを開く") }
        Button(
            onClick = { onRun(goal) },
            enabled = goal.isNotBlank(),
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("実行") }
    }
}

@Composable
private fun Running(state: AgentUiState, onStop: () -> Unit) {
    Text("実行中", style = MaterialTheme.typography.titleLarge)
    Text("${state.step}/${AgentLoopManager.MAX_STEPS}  ${state.status}", style = MaterialTheme.typography.bodyLarge)
    Button(
        onClick = onStop,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
    ) { Text("停止") }
}
