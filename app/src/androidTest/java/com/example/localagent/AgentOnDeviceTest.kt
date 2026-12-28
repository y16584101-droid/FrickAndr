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

    /** 画面の「初期化」で、入力、ログ、選んだモデルが最初の状態に戻ること。 */
    @Test
    fun resetReturnsToInitialState() {
        val (loop, _) = run(Script { _, _ -> """{"thought":"終わり","action":"done","reason":"初期化の試験"}""" })
        app.loopManager = loop
        AgentSettings(context).mode = ModelMode.LITERT_NPU
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        Thread.sleep(4_000)
        repeat(3) {
            shell("input swipe 540 1900 540 500 300")
            Thread.sleep(700)
        }
        press("初期化")
        picture("6_reset_dialog")
        press("初期化する")
        Thread.sleep(1_500)
        picture("7_after_reset")
        assertEquals(AgentUiState(), loop.state.value)
        assertEquals(ModelMode.AUTO, AgentSettings(context).mode)
    }

    private fun press(label: String) {
        val node = automation.windows.flatMap { nodes(it.root) }.first { it.text?.toString() == label }
        val r = Rect().also(node::getBoundsInScreen)
        shell("input tap ${r.centerX()} ${r.centerY()}")
        Thread.sleep(1_200)
    }

    /** アシスタントの候補に出て、既定にでき、長押しと同じ呼び出しで入力欄が開くこと。 */
    @Test
    fun worksAsDefaultAssistant() {
        val seen = mutableListOf<String>()
        app.loopManager = AgentLoopManager(
            Script { step, ui ->
                seen += ui.toString()
                if (step == 1) """{"thought":"下を見る","action":"scroll_down"}"""
                else """{"thought":"終わり","action":"done","reason":"呼び出しの試験"}"""
            },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        val role = "android.app.role.ASSISTANT"
        shell("cmd role add-role-holder $role ${context.packageName}")
        Thread.sleep(1_500)
        assertTrue(shell("cmd role get-role-holders $role"), context.packageName in shell("cmd role get-role-holders $role"))
        shell("am start -a android.settings.SETTINGS")
        Thread.sleep(2_500)
        shell("input keyevent KEYCODE_ASSIST")
        Thread.sleep(3_500)
        picture("4_assistant")
        val texts = automation.windows.flatMap { nodes(it.root) }.mapNotNull { it.text?.toString() }
        assertTrue(texts.toString(), "何をしますか？" in texts)
        // 画面の切り替えではなく、設定アプリの上に重なったウィンドウであること
        assertTrue(automation.windows.any { it.root != null && it.root.packageName != context.packageName && it.type == AccessibilityWindowInfo.TYPE_APPLICATION })

        // 入力して実行すると、パネルが閉じて下の設定アプリから始まる
        shell("input text wifi")
        Thread.sleep(1_000)
        picture("5_assistant_typed")
        val run = automation.windows.flatMap { nodes(it.root) }.first { it.text?.toString() == "実行" }
        val r = Rect().also(run::getBoundsInScreen)
        shell("input tap ${r.centerX()} ${r.centerY()}")
        val end = runBlocking { withTimeout(20_000) { app.loopManager.state.first { !it.running && it.step > 0 } } }
        end.logs.forEach { Log.i(TAG, "アシスタント ${it.kind.label}: ${it.text}") }
        assertTrue(end.status, "呼び出しの試験" in end.status)
        assertTrue("設定アプリの画面を読めている", seen.first() != "[]")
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
