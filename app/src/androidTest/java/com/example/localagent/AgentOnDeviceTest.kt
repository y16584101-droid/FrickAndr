package com.example.localagent

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 本物のAndroidの上で、画面の読み取り、タップ、入力、スクロール、オーバーレイ、緊急停止を確かめる。
 * LLMの代わりに、届いた画面JSONを見て決まった手順を返す台本を使う（モデルの賢さはここでは測らない）。
 */
@RunWith(AndroidJUnit4::class)
class AgentOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val automation: UiAutomation =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val app = context.applicationContext as AgentApplication

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    private fun picture(name: String) {
        val bitmap = automation.takeScreenshot() ?: return
        FileOutputStream(File(context.getExternalFilesDir(null), "$name.png")).use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    /** 失敗の原因を追えるように、今の画面の部品をそのまま記録する。 */
    private fun logTree(node: AccessibilityNodeInfo?, depth: Int) {
        if (node == null || depth > 30) return
        Log.i(
            TAG,
            "木 " + " ".repeat(depth) + node.className?.toString()?.substringAfterLast('.') +
                " 「${node.text ?: node.contentDescription ?: ""}」 押せる=${node.isClickable} " +
                "切替=${node.isCheckable} 有効=${node.isEnabled} 見える=${node.isVisibleToUser}",
        )
        for (i in 0 until node.childCount) logTree(node.getChild(i), depth + 1)
    }

    private lateinit var service: AgentAccessibilityService

    @Before
    fun enableService() {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        shell("appops set ${context.packageName} MANAGE_EXTERNAL_STORAGE allow")
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        Thread.sleep(3_000)
        if (AgentAccessibilityService.connected.value == null) picture("0_first_launch")
        shell("settings put secure enabled_accessibility_services ${context.packageName}/${AgentAccessibilityService::class.java.name}")
        shell("settings put secure accessibility_enabled 1")
        service = runBlocking {
            withTimeout(30_000) { AgentAccessibilityService.connected.filterNotNull().first() }
        }
    }

    private class Script(private val next: suspend (step: Int, ui: List<JSONObject>) -> String) : LlmGateway {
        private var step = 0
        override suspend fun prepare(mode: ModelMode, modelPath: String?, log: (String) -> Unit) = "台本"
        override fun beginRun() = Unit
        override suspend fun release() = Unit
        override suspend fun worksInBackground(mode: ModelMode) = true
        override suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply {
            val prompt = request.buildPrompt(900)
            if (request.kind == TaskKind.PLAN) return LlmReply("""{"plan":["設定を開く"]}""", "台本", 0)
            val json = prompt.substringAfter("UI: ").substringBeforeLast("\nJSON:")
            Log.i(TAG, "tokens=${TokenEstimator.estimate(prompt)} ui=$json")
            val array = JSONObject(json).optJSONArray("ui")
            val ui = if (array == null) emptyList() else (0 until array.length()).map { array.getJSONObject(it) }
            return LlmReply(next(++step, ui), "台本", 0)
        }
    }

    private fun run(script: Script): Pair<AgentLoopManager, AgentUiState> = runBlocking {
        val loop = AgentLoopManager(script, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        assertTrue(loop.start("設定を開いて battery を検索して", ModelMode.AUTO, null, service))
        val end = withTimeout(120_000) { loop.state.first { !it.running } }
        end.logs.forEach { Log.i(TAG, "手順${it.step} ${it.kind.label}: ${it.text}") }
        Log.i(TAG, "終了: ${end.status}")
        loop to end
    }

    private fun JSONObject.at() = getJSONArray("xy").let { """"x":${it.getInt(0)},"y":${it.getInt(1)}""" }

    @Test
    fun operatesSettingsApp() {
        val script = Script { step, ui ->
            picture("1_step$step")
            when (step) {
                1 -> """{"thought":"設定を開く","action":"launch_app","packageName":"com.android.settings"}"""
                2 -> """{"thought":"下を見る","action":"scroll_down"}"""
                3 -> """{"thought":"上へ戻るため開き直す","action":"home"}"""
                4 -> """{"thought":"設定を開く","action":"launch_app","packageName":"com.android.settings"}"""
                5 -> {
                    val search = ui.first { (it.optString("t") + it.optString("d")).contains("search", ignoreCase = true) }
                    """{"thought":"検索を開く","action":"tap",${search.at()}}"""
                }

                6 -> {
                    val field = ui.first { it.optInt("edit") == 1 }
                    """{"thought":"文字を入れる","action":"input_text",${field.at()},"text":"battery"}"""
                }

                7 -> {
                    assertTrue(ui.any { it.optInt("edit") == 1 && it.optString("t") == "battery" })
                    """{"thought":"戻る","action":"back"}"""
                }

                else -> """{"thought":"終わり","action":"done","reason":"台本どおりに動きました"}"""
            }
        }
        val (_, end) = run(script)
        picture("2_finished")
        assertTrue(end.status, "台本どおりに動きました" in end.status)
        assertEquals(8, end.step)
        assertTrue(end.logs.none { it.kind == LogKind.ERROR })
    }

    private fun nodes(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> =
        if (root == null) emptyList() else listOf(root) + (0 until root.childCount).flatMap { nodes(root.getChild(it)) }

    private fun stopWith(press: () -> Unit): AgentUiState = runBlocking {
        // 停止ボタンと音量ボタンは、アプリ本体の自律ループにつながっている
        val loop = AgentLoopManager(
            Script { _, _ -> awaitCancellation() },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        app.loopManager = loop
        assertTrue(loop.start("止める試験", ModelMode.AUTO, null, service))
        withTimeout(20_000) { loop.state.first { it.step == 1 } }
        delay(1_000)
        picture("3_overlay")
        press()
        withTimeout(10_000) { loop.state.first { !it.running } }
    }

    @Test
    fun volumeKeyStopsImmediately() {
        // input keyevent は入力フィルターを通らずユーザー補助に届かない。
        // この合図を見た device-test.sh が、エミュレーターの外から本物のボタンとして押す
        val end = stopWith { Log.i(TAG, "PRESS_VOLUME_DOWN") }
        assertEquals("停止しました", end.status)
        assertTrue(end.logs.any { "音量ボタン" in it.text })
    }

    @Test
    fun floatingStopButtonStopsImmediately() {
        val end = stopWith {
            val button = automation.windows.flatMap { nodes(it.root) }
                .first {
                    it.text?.toString() == "停止" && it.className?.toString() == "android.widget.Button" && it.window?.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                }
            val r = Rect().also(button::getBoundsInScreen)
            shell("input tap ${r.centerX()} ${r.centerY()}")
        }
        assertEquals("停止しました", end.status)
        assertTrue(end.logs.any { "停止ボタン" in it.text })
        assertFalse(app.loopManager.isRunning)
    }

    /** 質問には決まった文を少しずつ返し、操作では台本の手順を返す。 */
    private class Talker(private val answer: String, private val steps: List<String> = emptyList(), private val engine: String = "Gemini Nano") : LlmGateway {
        private var step = 0
        override suspend fun prepare(mode: ModelMode, modelPath: String?, log: (String) -> Unit) = "台本"
        override fun beginRun() = Unit
        override suspend fun release() = Unit
        override suspend fun worksInBackground(mode: ModelMode) = true
        override suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply {
            if (request.kind == TaskKind.PLAN) return LlmReply("""{"plan":["設定を開く"]}""", "台本", 0)
            if (request.kind != TaskKind.CHAT) {
                delay(700)
                return LlmReply(steps[step++], "台本", 0)
            }
            delay(1_500)
            for (end in answer.indices step 6) {
                if (request.onPartial?.invoke(answer.take(end)) == false) break
                delay(30)
            }
            return LlmReply(answer, engine, 0)
        }
    }

    private fun use(llm: LlmGateway) {
        val loop = AgentLoopManager(llm, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        app.loopManager = loop
        runBlocking { app.chat.clear() }
        app.chat = app.createChat(llm, loop)
    }

    private fun openApp() {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        Thread.sleep(3_500)
    }

    private fun allNodes() = automation.windows.flatMap { nodes(it.root) }

    private fun press(label: String) {
        val node = allNodes().firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }
        assertTrue("「$label」が見つかる: ${allNodes().mapNotNull { it.text ?: it.contentDescription }}", node != null)
        val r = Rect().also(node!!::getBoundsInScreen)
        shell("input tap ${r.centerX()} ${r.centerY()}")
        Thread.sleep(1_200)
    }

    private fun chatSettled(): List<ChatItem> = runBlocking {
        delay(300)
        withTimeout(60_000) { app.chat.state.first { !it.busy } }.items
    }

    /** 会話、その場の書き換え、画面の操作、足りない許可の案内を、実際の画面で通す。 */
    @Test
    fun chatScreenShowsEverything() {
        use(
            Talker(
                "冷蔵庫にありそうなもので、すぐ作れる3つです。\n\n1. **親子丼**: 鶏肉と卵があれば15分でできます。\n" +
                    "2. **豚キムチ**: 炒めるだけなので、いちばん早いです。\n3. **鮭のホイル焼き**: 包んで10分待つだけです。\n\n" +
                    "迷ったら豚キムチがおすすめです。",
                listOf(
                    """{"thought":"設定を開く","action":"launch_app","packageName":"com.android.settings"}""",
                    """{"thought":"下を見る","action":"scroll_down"}""",
                    """{"thought":"上へ戻る","action":"scroll_up"}""",
                    """{"thought":"終わり","action":"done","reason":"設定の画面を下まで確認しました"}""",
                ),
            ),
        )
        openApp()
        picture("a_empty")
        press("入力欄")
        Thread.sleep(1_500)
        picture("b_keyboard")
        press("おまかせ")
        picture("c_ask")
        press("おまかせ")
        shell("input keyevent KEYCODE_BACK")
        Thread.sleep(800)

        app.chat.send("夕飯のメニューを3つ考えて")
        Thread.sleep(1_000)
        picture("d_thinking")
        val answer = chatSettled().last() as ChatItem.Answer
        assertTrue(answer.text, "豚キムチ" in answer.text)
        Thread.sleep(900)
        picture("e_answer")

        shell("appops set ${context.packageName} WRITE_SETTINGS allow")
        app.chat.send("明るさを40%にして")
        assertTrue((chatSettled().last() as ChatItem.Changed).success)
        assertEquals("102", shell("settings get system screen_brightness").trim())
        app.chat.send("音量を30%にして")
        assertTrue((chatSettled().last() as ChatItem.Changed).success)
        shell("appops set ${context.packageName} WRITE_SETTINGS deny")
        app.chat.send("自動回転をオンにして")
        assertEquals(Need.WRITE_SETTINGS, (chatSettled().last() as ChatItem.Missing).need)
        Thread.sleep(3_500)
        picture("f_changes")

        app.chat.send("設定を開いて下まで見て", Ask.OPERATE)
        Thread.sleep(5_000)
        picture("g_running")
        val run = chatSettled().last() as ChatItem.Run
        Log.i(TAG, "操作の記録: $run")
        openApp()
        picture("h_run_done")
        press("手順を見る")
        picture("i_run_steps")

        press("設定")
        Thread.sleep(800)
        picture("j_settings")
        shell("input swipe 540 1900 540 500 300")
        Thread.sleep(1_200)
        picture("k_settings_bottom")
        press("戻る")
        Thread.sleep(800)
        shell("cmd uimode night yes")
        Thread.sleep(3_000)
        picture("l_dark_chat")
        press("新しい会話")
        Thread.sleep(1_200)
        picture("m_dark_empty")
        assertTrue(app.chat.state.value.items.isEmpty())
        press("設定")
        Thread.sleep(800)
        picture("n_dark_settings")
        shell("cmd uimode night no")
        Thread.sleep(1_500)
    }

    /** キーが暗号化されて残り、初期化で消えること。 */
    @Test
    fun keyVaultKeepsAndForgetsKeys() {
        val secret = "made-up-key-for-this-test-0123456789"
        app.keys.clear()
        assertTrue(app.keys.save(OnlineProvider.CLAUDE, secret))
        assertEquals(secret, KeyVault(context).load(OnlineProvider.CLAUDE))
        assertEquals(null, app.keys.load(OnlineProvider.GEMINI))
        val stored = java.io.File(context.dataDir, "shared_prefs").listFiles().orEmpty().joinToString { it.readText() }
        assertFalse(secret in stored)
        app.keys.clear()
        assertFalse(app.keys.has(OnlineProvider.CLAUDE))
        assertEquals(null, app.keys.load(OnlineProvider.CLAUDE))
    }

    /** 設定画面からオンラインを選び、でたらめなキーで3社の本物の窓口まで届くこと。 */
    @Test
    fun onlineSettingsReachTheRealProviders() {
        app.keys.clear()
        AgentSettings(context).clear()
        use(HybridLlmRouter(context, app.online) { app.isInForeground })
        openApp()
        press("設定")
        shell("input swipe 540 1700 540 900 400")
        Thread.sleep(1_200)
        press("オンライン")
        picture("o_online_no_key")
        shell("input swipe 540 1900 540 700 400")
        Thread.sleep(1_200)
        press("APIキー")
        shell("input text made-up-key-for-this-test-0123456789")
        Thread.sleep(1_500)
        picture("p_online_typing")
        press("保存して試す")
        Thread.sleep(8_000)
        picture("q_online_rejected")
        assertTrue(app.keys.isRejected(OnlineProvider.GEMINI))

        val problems = OnlineProvider.entries.associateWith { provider ->
            val engine = OnlineEngine({ OnlineChoice(provider, provider.models.first(), "made-up-key-for-this-test-0123456789") })
            runBlocking {
                try {
                    engine.check()
                } catch (e: LlmUnavailableException) {
                    Log.i(TAG, "${provider.label}: ${e.message}")
                    e
                }
            }
        }
        problems.forEach { (provider, e) -> assertTrue("${provider.label}: $e", e is OnlineKeyException) }

        openApp()
        app.chat.send("こんにちは")
        assertEquals(Need.ONLINE_KEY, (chatSettled().last() as ChatItem.Missing).need)
        Thread.sleep(1_000)
        picture("r_online_need_key")
        press("オンラインAIの設定を開く")
        picture("u_online_from_card")
        press("Claude")
        picture("v_online_claude")
        press("GPT")
        picture("w_online_gpt")
        press("戻る")
        use(Talker("オンラインAIの返事は、こう出ます。", engine = "GPT-6.3 Astra（オンライン）"))
        openApp()
        app.chat.send("オンラインで答えて")
        Thread.sleep(900)
        picture("s_online_thinking")
        chatSettled()
        Thread.sleep(800)
        picture("t_online_chat")
        app.keys.clear()
        AgentSettings(context).clear()
    }

    /**
     * 本物の設定ページで、「しました」と言うのは本当に変わったときだけであること。
     * Androidがスイッチを隠しているページでは、何も押さずに本人へ任せること。
     */
    @Test
    fun flipsRealSwitchesOrHandsThemOver() {
        use(HybridLlmRouter(context) { app.isInForeground })
        openApp()
        val outcomes = listOf(
            Triple("Wi-Fi", "wifi_on", "global"),
            Triple("Bluetooth", "bluetooth_on", "global"),
            Triple("位置情報", "location_mode", "secure"),
        ).map { (name, key, table) ->
            fun value() = shell("settings get $table $key").trim()
            val before = value()
            val word = if (before == "0") "オン" else "オフ"
            app.chat.send("${name}を${word}にして")
            val run = chatSettled().last() as ChatItem.Run
            Thread.sleep(1_500)
            val after = value()
            Log.i(TAG, "$name: $before -> $after $run")
            app.loopManager.state.value.logs.forEach { Log.i(TAG, "$name ${it.kind.label}: ${it.text}") }
            picture("o_switch_$key")
            when (run.outcome) {
                Outcome.DONE -> assertTrue("${name}が本当に変わった", before != after)
                Outcome.HANDED -> assertEquals("${name}に触っていない", before, after)
                else -> {
                    logTree(automation.rootInActiveWindow, 0)
                    throw AssertionError("$name: $run")
                }
            }
            run.outcome
        }
        openApp()
        picture("o_wifi_chat")
        assertTrue("自動で切り替えられるページがある: $outcomes", Outcome.DONE in outcomes)
    }

    /** 設定画面の「初期化」で、会話、記録、選んだモデルが最初の状態に戻ること。 */
    @Test
    fun resetReturnsToInitialState() {
        use(Talker("こんにちは。"))
        app.chat.send("こんにちは")
        assertEquals(2, chatSettled().size)
        app.loopManager.note(LogKind.INFO, "初期化の試験")
        AgentSettings(context).mode = ModelMode.LITERT_NPU
        openApp()
        press("設定")
        repeat(3) {
            shell("input swipe 540 1900 540 500 300")
            Thread.sleep(700)
        }
        press("初期化")
        picture("6_reset_dialog")
        press("初期化する")
        Thread.sleep(1_500)
        picture("7_after_reset")
        assertEquals(AgentUiState(), app.loopManager.state.value)
        assertEquals(ChatUiState(), app.chat.state.value)
        assertEquals(ModelMode.AUTO, AgentSettings(context).mode)
    }

    /** アシスタントの候補に出て、既定にでき、長押しと同じ呼び出しで入力欄が開くこと。 */
    @Test
    fun worksAsDefaultAssistant() {
        use(Talker("はい、ここで答えます。続きはアプリでも見られます。", listOf("""{"thought":"終わり","action":"done","reason":"呼び出しの試験"}""")))
        val role = "android.app.role.ASSISTANT"
        shell("cmd role add-role-holder $role ${context.packageName}")
        Thread.sleep(1_500)
        assertTrue(shell("cmd role get-role-holders $role"), context.packageName in shell("cmd role get-role-holders $role"))
        shell("am start -a android.settings.SETTINGS")
        Thread.sleep(2_500)
        shell("input keyevent KEYCODE_ASSIST")
        Thread.sleep(3_500)
        picture("4_assistant")
        assertTrue(allNodes().any { it.contentDescription?.toString() == "入力欄" })
        // 画面の切り替えではなく、設定アプリの上に重なったウィンドウであること
        assertTrue(automation.windows.any { it.root != null && it.root.packageName != context.packageName && it.type == AccessibilityWindowInfo.TYPE_APPLICATION })

        // 質問の答えは、下のアプリを切り替えずにパネルの中に出る
        shell("input text hello")
        Thread.sleep(1_000)
        picture("5_assistant_typed")
        press("送信")
        assertTrue(chatSettled().last() is ChatItem.Answer)
        Thread.sleep(1_200)
        picture("5b_assistant_answer")
        assertTrue(allNodes().any { "ここで答えます" in (it.text ?: "") })

        // 操作を頼むと、パネルが閉じて下の設定アプリから始まる
        app.chat.send("下まで見て", Ask.OPERATE)
        val run = chatSettled().last() as ChatItem.Run
        Log.i(TAG, "アシスタント: $run")
        Thread.sleep(1_000)
        assertFalse(allNodes().any { it.text?.toString() == "アプリで続ける" })
    }

    @Test
    fun realRouterExplainsMissingModel() = runBlocking {
        val loop = AgentLoopManager(HybridLlmRouter(context) { true }, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        assertTrue(loop.start("モデルなしの試験", ModelMode.AUTO, null, service))
        val end = withTimeout(60_000) { loop.state.first { !it.running } }
        end.logs.forEach { Log.i(TAG, "モデルなし ${it.kind.label}: ${it.text}") }
        assertEquals("モデルを使えないため止まりました", end.status)
    }

    private companion object {
        const val TAG = "AgentTest"
    }
}
