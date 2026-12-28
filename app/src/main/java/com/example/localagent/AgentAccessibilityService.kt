package com.example.localagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** 画面の読み取りと操作を受け持つユーザー補助サービス。動くのは自律ループが呼んだときだけ。 */
class AgentAccessibilityService : AccessibilityService(), AgentDevice {

    private lateinit var overlay: AgentOverlay
    private lateinit var assistPanel: AssistPanel
    private val loop: AgentLoopManager get() = (application as AgentApplication).loopManager

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = AgentOverlay(this) { loop.stop("停止ボタン") }
        assistPanel = AssistPanel(this)
        _connected.value = this
    }

    /** 画面の内容は自律ループが必要なときに読むので、イベントでは何もしない。 */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        shutDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    private fun shutDown() {
        if (_connected.value !== this) return
        _connected.value = null
        loop.stop("ユーザー補助がオフになりました")
        overlay.hide()
        assistPanel.hide()
    }

    /** デジタルアシスタントとして呼ばれたとき、今の画面の上に入力欄を出す。 */
    fun openAssistPanel() = assistPanel.show()

    /** 実行中だけ、音量ボタンのどちらかで緊急停止する。止まっているときは普通の音量操作のまま。 */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val isVolume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!isVolume || !loop.isRunning) return false
        if (event.action == KeyEvent.ACTION_DOWN) loop.stop("音量ボタン")
        return true
    }

    // region 画面の読み取り

    override suspend fun capture(): ScreenSnapshot? = withContext(Dispatchers.Default) {
        val root = currentRoot() ?: return@withContext null
        val screen = screenBounds()
        val collector = NodeCollector(screen)
        collector.visit(root, 0)
        val packageName = root.packageName?.toString().orEmpty()
        ScreenSnapshot(
            packageName = packageName,
            title = windowTitle(root),
            width = screen.width(),
            height = screen.height(),
            elements = collector.elements,
            canScroll = collector.canScroll,
            isAgentApp = packageName == this@AgentAccessibilityService.packageName,
        )
    }

    /** 操作対象のウィンドウ。自分のオーバーレイとキーボードは選ばない。 */
    private fun currentRoot(): AccessibilityNodeInfo? {
        val candidates = windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM
        }
        val window = candidates.firstOrNull { it.isActive }
            ?: candidates.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxByOrNull { it.layer }
        return window?.root ?: rootInActiveWindow
    }

    private fun windowTitle(root: AccessibilityNodeInfo): String =
        root.window?.title?.toString()?.trim()?.take(MAX_TEXT).orEmpty()

    private fun screenBounds(): Rect =
        Rect(getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds)

    /** UIツリーをたどり、操作できる要素だけを集める。 */
    private class NodeCollector(private val screen: Rect) {
        val elements = mutableListOf<UiElement>()
        var canScroll = false
            private set
        private var visited = 0

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || visited++ > MAX_NODES || elements.size >= MAX_ELEMENTS) return
            if (!node.isVisibleToUser) return
            if (node.isScrollable) canScroll = true
            if (isActionable(node)) toElement(node)?.let { elements += it }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { visit(it, depth + 1) }
            }
        }

        private fun toElement(node: AccessibilityNodeInfo): UiElement? {
            val bounds = Rect().also(node::getBoundsInScreen)
            // 画面の外へはみ出した部分は押せないので、見えている範囲に切り詰める
            if (!bounds.intersect(screen) || bounds.width() < 4 || bounds.height() < 4) return null
            val description = clean(node.contentDescription)
            val ownText = if (node.isPassword) "" else clean(node.text)
            val hint = if (node.isEditable && ownText.isEmpty()) clean(node.hintText) else ""
            val text = when {
                ownText.isNotEmpty() -> ownText
                hint.isNotEmpty() -> hint
                description.isEmpty() -> childText(node)
                else -> ""
            }
            return UiElement(
                text = text,
                description = description,
                viewId = node.viewIdResourceName?.substringAfter(":id/").orEmpty(),
                className = node.className?.toString()?.substringAfterLast('.').orEmpty(),
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom,
                clickable = node.isClickable || node.isCheckable,
                editable = node.isEditable,
                checked = if (node.isCheckable) isChecked(node) else null,
                password = node.isPassword,
            )
        }

        /** 設定の行のように、押せる枠の中に文字が別の部品として入っている場合、その文字を枠の名前にする。 */
        private fun childText(node: AccessibilityNodeInfo): String {
            val parts = mutableListOf<String>()
            fun walk(current: AccessibilityNodeInfo, depth: Int) {
                if (depth > 6 || parts.size >= 3) return
                for (i in 0 until current.childCount) {
                    val child = current.getChild(i) ?: continue
                    if (!child.isVisibleToUser || child.isPassword || isActionable(child)) continue
                    val text = clean(child.text).ifEmpty { clean(child.contentDescription) }
                    if (text.isNotEmpty() && parts.size < 3) parts += text
                    walk(child, depth + 1)
                }
            }
            walk(node, 0)
            return parts.joinToString(" / ").take(MAX_TEXT)
        }

        private fun clean(value: CharSequence?): String =
            value?.toString()?.replace(WHITESPACE, " ")?.trim()?.take(MAX_TEXT).orEmpty()
    }

    // endregion

    // region 操作の実行

    override suspend fun perform(action: AgentAction, target: UiElement?): ActionResult = when (action) {
        is AgentAction.Tap -> tap(action, target)
        is AgentAction.InputText -> inputText(action, target)
        AgentAction.ScrollDown -> scrollDown()
        AgentAction.Back -> global(GLOBAL_ACTION_BACK, "戻りました")
        AgentAction.Home -> global(GLOBAL_ACTION_HOME, "ホームを開きました")
        is AgentAction.LaunchApp -> launchApp(action.packageName)
        is AgentAction.Done -> ActionResult(true, action.reason)
    }

    private fun global(id: Int, message: String): ActionResult =
        if (performGlobalAction(id)) ActionResult(true, message) else ActionResult(false, "システム操作に失敗しました")

    private suspend fun tap(action: AgentAction.Tap, target: UiElement?): ActionResult {
        val path = Path().apply { moveTo(action.x.toFloat(), action.y.toFloat()) }
        if (gesture(path, TAP_MS, Rect(action.x, action.y, action.x + 1, action.y + 1))) {
            return ActionResult(true, "(${action.x}, ${action.y}) をタップしました")
        }
        // ジェスチャーがシステムに取り消されたら、部品を直接クリックする
        val clicked = target?.let { findNode(it) }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        return if (clicked) {
            ActionResult(true, "「${target.label}」を直接押しました")
        } else {
            ActionResult(false, "(${action.x}, ${action.y}) をタップできませんでした")
        }
    }

    private suspend fun inputText(action: AgentAction.InputText, target: UiElement?): ActionResult {
        val field = target?.let { findNode(it) } ?: return ActionResult(false, "入力欄が見つかりません")
        if (setText(field, action.text)) return ActionResult(true, "「${action.text}」を入力しました")

        // 触れるまで入力を受け付けない欄があるため、タップしてからもう一度試す
        tap(AgentAction.Tap(action.x, action.y), target)
        delay(FOCUS_WAIT_MS)
        val focused = currentRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable && !focused.isPassword && setText(focused, action.text)) {
            return ActionResult(true, "「${action.text}」を入力しました")
        }
        return ActionResult(false, "この欄には入力できませんでした")
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (node.isPassword) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    private suspend fun scrollDown(): ActionResult {
        val root = currentRoot() ?: return ActionResult(false, "画面を読み取れません")
        val list = findAll(root) { it.isScrollable && it.isVisibleToUser }
            .maxByOrNull { node -> Rect().also(node::getBoundsInScreen).let { it.width().toLong() * it.height() } }
        if (list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) {
            return ActionResult(true, "下へスクロールしました")
        }
        val screen = screenBounds()
        val x = screen.exactCenterX()
        val path = Path().apply {
            moveTo(x, screen.height() * 0.72f)
            lineTo(x, screen.height() * 0.30f)
        }
        val touched = Rect(x.toInt() - 1, (screen.height() * 0.30f).toInt(), x.toInt() + 1, (screen.height() * 0.72f).toInt())
        return if (gesture(path, SWIPE_MS, touched)) {
            ActionResult(true, "指の動きで下へスクロールしました")
        } else {
            ActionResult(false, "スクロールできませんでした")
        }
    }

    private fun launchApp(packageName: String): ActionResult {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return ActionResult(false, "$packageName を起動できません")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(intent)
            ActionResult(true, "$packageName を開きました")
        } catch (e: RuntimeException) {
            ActionResult(false, "$packageName を起動できません: ${e.message}")
        }
    }

    /** ジェスチャーを送り、終わるまで待つ。停止ボタンと重なる間だけオーバーレイを素通しにする。 */
    private suspend fun gesture(path: Path, durationMs: Long, area: Rect): Boolean = withContext(Dispatchers.Main) {
        val passThrough = overlay.covers(area)
        if (passThrough) {
            overlay.setTouchable(false)
            delay(OVERLAY_SETTLE_MS)
        }
        try {
            suspendCancellableCoroutine { continuation ->
                val description = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build()
                val callback = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
                if (!dispatchGesture(description, callback, null) && continuation.isActive) {
                    continuation.resume(false)
                }
            }
        } finally {
            if (passThrough) overlay.setTouchable(true)
        }
    }

    /** 読み取ったときの要素に対応する部品を、今の画面から探し直す。 */
    private fun findNode(element: UiElement): AccessibilityNodeInfo? {
        val root = currentRoot() ?: return null
        val screen = screenBounds()
        return findAll(root) { node ->
            val bounds = Rect().also(node::getBoundsInScreen)
            node.isEditable == element.editable &&
                isActionable(node) &&
                bounds.intersect(screen) &&
                bounds.left == element.left && bounds.top == element.top &&
                bounds.right == element.right && bounds.bottom == element.bottom
        }.firstOrNull()
    }

    private fun findAll(
        root: AccessibilityNodeInfo,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || visited++ > MAX_NODES) return
            if (matches(node)) found += node
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return found
    }

    override suspend fun launchableApps(): List<AppEntry> = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(intent, 0)
            .map { AppEntry(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
            .filter { it.packageName != packageName }
            .distinctBy { it.packageName }
    }

    // endregion

    // region オーバーレイ

    override fun showStatus(step: Int, maxSteps: Int, text: String) {
        overlay.showStatus(if (step == 0) text else "$step/$maxSteps  $text")
    }

    override suspend fun confirm(message: String): Boolean = overlay.confirm(message)

    override fun showFinished(text: String) = overlay.showFinished(text)

    // endregion

    companion object {
        private const val MAX_DEPTH = 60
        private const val MAX_NODES = 3_000
        private const val MAX_ELEMENTS = 120
        private const val MAX_TEXT = 60
        private const val TAP_MS = 60L
        private const val SWIPE_MS = 350L
        private const val FOCUS_WAIT_MS = 500L
        private const val OVERLAY_SETTLE_MS = 80L
        private val WHITESPACE = Regex("\\s+")

        private val _connected = MutableStateFlow<AgentAccessibilityService?>(null)

        /** ユーザー補助がオンでサービスが動いているときだけ値が入る。 */
        val connected: StateFlow<AgentAccessibilityService?> = _connected.asStateFlow()

        private fun isActionable(node: AccessibilityNodeInfo): Boolean =
            node.isEnabled && (node.isClickable || node.isEditable || node.isCheckable)

        private fun isChecked(node: AccessibilityNodeInfo): Boolean =
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
            } else {
                @Suppress("DEPRECATION")
                node.isChecked
            }
    }
}

/** 実行中ずっと最前面に出す、状態表示と停止ボタン。文字の部分をつかんで動かせる。 */
private class AgentOverlay(
    private val service: AccessibilityService,
    private val onStop: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private val hideLater = Runnable { removeView() }

    private var root: LinearLayout? = null
    private lateinit var label: TextView
    private lateinit var stopButton: Button
    private lateinit var allowButton: Button
    private var pendingConfirmation: CompletableDeferred<Boolean>? = null

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = dp(56)
        // 出入りはOS標準のフェードに任せる
        windowAnimations = android.R.style.Animation_Toast
    }

    fun showStatus(text: String) = onMain {
        handler.removeCallbacks(hideLater)
        ensureView()
        label.text = text
        stopButton.text = "停止"
        stopButton.visibility = View.VISIBLE
        allowButton.visibility = View.GONE
    }

    /** 「押す」なら true。「やめる」、停止、音量ボタンなら false か取り消しになる。 */
    suspend fun confirm(message: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            ensureView()
            pendingConfirmation = answer
            label.text = message
            stopButton.text = "やめる"
            allowButton.visibility = View.VISIBLE
        }
        return try {
            answer.await()
        } finally {
            onMain {
                pendingConfirmation = null
                if (root != null) {
                    stopButton.text = "停止"
                    allowButton.visibility = View.GONE
                }
            }
        }
    }

    fun showFinished(text: String) = onMain {
        if (root == null) return@onMain
        label.text = text
        stopButton.visibility = View.GONE
        allowButton.visibility = View.GONE
        handler.removeCallbacks(hideLater)
        handler.postDelayed(hideLater, FINISHED_MS)
    }

    fun hide() = onMain { removeView() }

    /** メインスレッドから呼ぶ。 */
    fun covers(area: Rect): Boolean {
        val view = root ?: return false
        val position = IntArray(2).also(view::getLocationOnScreen)
        val margin = dp(4)
        return Rect(
            position[0] - margin,
            position[1] - margin,
            position[0] + view.width + margin,
            position[1] + view.height + margin,
        ).intersect(area)
    }

    /** メインスレッドから呼ぶ。 */
    fun setTouchable(touchable: Boolean) {
        val view = root ?: return
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        windowManager.updateViewLayout(view, params)
    }

    private fun ensureView() {
        if (root != null) return
        label = TextView(service).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(200)
            setPadding(dp(4), 0, dp(10), 0)
        }
        allowButton = pillButton("押す", Color.parseColor("#2E7D5B")).apply {
            visibility = View.GONE
            setOnClickListener { pendingConfirmation?.complete(true) }
        }
        stopButton = pillButton("停止", Color.parseColor("#C62828")).apply {
            setOnClickListener {
                val confirmation = pendingConfirmation
                if (confirmation != null) confirmation.complete(false) else onStop()
            }
        }
        val container = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F01B1F1E"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), Color.parseColor("#557FE0C3"))
            }
            addView(label)
            addView(allowButton, buttonLayout())
            addView(stopButton, buttonLayout())
        }
        enableDrag(container)
        windowManager.addView(container, params)
        root = container
    }

    private fun buttonLayout() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply {
        marginStart = dp(6)
    }

    private fun pillButton(text: String, color: Int) = Button(service).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.WHITE)
        textSize = 14f
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(16), 0, dp(16), 0)
        backgroundTintList = null
        background = GradientDrawable().apply {
            this.color = ColorStateList.valueOf(color)
            cornerRadius = dp(22).toFloat()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag(view: View) {
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        view.setOnTouchListener { touched, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downX = event.rawX
                    downY = event.rawY
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (event.rawX - downX).toInt()
                    params.y = (startY + (event.rawY - downY).toInt()).coerceAtLeast(0)
                    windowManager.updateViewLayout(touched, params)
                }
            }
            true
        }
    }

    private fun removeView() {
        handler.removeCallbacks(hideLater)
        root?.let(windowManager::removeView)
        root = null
        pendingConfirmation = null
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private companion object {
        const val FINISHED_MS = 5_000L
    }
}
