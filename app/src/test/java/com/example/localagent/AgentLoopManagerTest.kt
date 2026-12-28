package com.example.localagent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FakeLlm(private val replies: suspend (step: Int) -> String) : LlmGateway {
    val prompts = mutableListOf<String>()
    private var calls = 0
    var released = 0

    override suspend fun prepare(mode: ModelMode, modelPath: String?, log: (String) -> Unit) = "テスト用"
    override fun beginRun() = Unit
    override suspend fun worksInBackground(mode: ModelMode) = true
    override suspend fun release() {
        released++
    }
    override suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply {
        val prompt = request.buildPrompt(900)
        if (request.kind == TaskKind.CHAT) {
            prompts += prompt
            val whole = replies(++calls)
            // 本物と同じように、書けたところから順に渡す
            for (end in 1..whole.length) if (!request.onPartial!!(whole.take(end))) return LlmReply(whole.take(end), "test", 1)
            return LlmReply(whole, "test", 1)
        }
        if (request.kind == TaskKind.PLAN) return LlmReply("""{"plan":["設定を開く"]}""", "test", 1)
        prompts += prompt
        return LlmReply(replies(++calls), "test", 1)
    }
}

/** 設定アプリのWi-Fiスイッチを持つ、小さな偽の端末。 */
internal class FakeDevice(private val approve: Boolean = true) : AgentDevice {
    var app = "com.example.localagent"
    var wifi = true
    val performed = mutableListOf<AgentAction>()
    var finished: String? = null
    var extra: UiElement? = null
    var hidesSwitch = false

    override suspend fun capture(): ScreenSnapshot = if (app == "com.example.localagent") {
        screen(app = app, own = true)
    } else {
        screen(*listOfNotNull(element("Wi-Fi", 500, 500, checked = wifi).takeUnless { hidesSwitch }, extra).toTypedArray(), app = app)
    }

    override suspend fun perform(action: AgentAction, target: UiElement?): ActionResult {
        performed += action
        when (action) {
            is AgentAction.LaunchApp -> app = action.packageName
            is AgentAction.OpenSettings -> app = "com.android.settings"
            is AgentAction.Tap -> if (target?.text == "Wi-Fi") wifi = !wifi
            else -> Unit
        }
        return ActionResult(true, "ok")
    }

    override suspend fun launchableApps() = listOf(AppEntry("設定", "com.android.settings"))
    override fun showStatus(step: Int, maxSteps: Int, text: String) = Unit
    override suspend fun confirm(message: String) = approve
    override fun showFinished(text: String) {
        finished = text
    }
}

class AgentLoopManagerTest {
    private val open = """{"thought":"設定を開く","action":"launch_app","packageName":"com.android.settings"}"""
    private val tapWifi = """{"thought":"切る","action":"tap","x":500,"y":500}"""

    private fun runLoop(llm: LlmGateway, device: AgentDevice): AgentUiState = runBlocking {
        val loop = AgentLoopManager(llm, CoroutineScope(SupervisorJob() + Dispatchers.Default), transitionDelayMs = 0)
        assertTrue(loop.start("設定アプリを開いてWi-Fiをオフにして", ModelMode.AUTO, null, device))
        withTimeout(10_000) { loop.state.first { !it.running } }
    }

    @Test
    fun opensSettingsTurnsOffWifiAndFinishes() {
        val device = FakeDevice()
        val llm = FakeLlm { listOf(open, tapWifi, """{"action":"done","reason":"オフにしました"}""")[it - 1] }
        val state = runLoop(llm, device)
        assertFalse(device.wifi)
        assertEquals(listOf(AgentAction.LaunchApp("com.android.settings"), AgentAction.Tap(500, 500)), device.performed)
        assertEquals(3, state.step)
        assertTrue(device.finished!!, "オフにしました" in device.finished!!)
        assertTrue("前の操作の結果が伝わる", "screen changed" in llm.prompts.last())
    }

    @Test
    fun flipsSettingsSwitchWithoutAnyModel() = runBlocking {
        val device = FakeDevice()
        val loop = AgentLoopManager(
            FakeLlm { throw AssertionError("LLMは使わない") },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transitionDelayMs = 0,
        )
        val shortcut = Shortcut(AgentAction.OpenSettings(SettingsPage.WIFI), false, SettingsPage.WIFI)
        assertTrue(loop.start("Wi-Fiをオフにして", ModelMode.AUTO, null, device, shortcut))
        val end = withTimeout(10_000) { loop.state.first { !it.running } }
        assertFalse(device.wifi)
        assertEquals(Outcome.DONE, end.outcome)
        assertEquals("Wi-Fiをオフにしました", end.status)
    }

    /** Androidが隠しているスイッチは、ほかの物を押したりせず本人に任せること。 */
    @Test
    fun handsOverSwitchThatAndroidHides() = runBlocking {
        val device = FakeDevice().apply {
            hidesSwitch = true
            extra = element("モバイルデータ", 500, 900, checked = true)
        }
        val loop = AgentLoopManager(
            FakeLlm { throw AssertionError("LLMは使わない") },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transitionDelayMs = 0,
        )
        val shortcut = Shortcut(AgentAction.OpenSettings(SettingsPage.WIFI), false, SettingsPage.WIFI)
        assertTrue(loop.start("Wi-Fiをオフにして", ModelMode.AUTO, null, device, shortcut))
        val end = withTimeout(10_000) { loop.state.first { !it.running } }
        assertEquals(Outcome.HANDED, end.outcome)
        assertEquals(listOf<AgentAction>(AgentAction.OpenSettings(SettingsPage.WIFI)), device.performed)
        assertTrue(device.wifi)
    }

    @Test
    fun resetStopsAndClearsEverything() = runBlocking {
        val llm = FakeLlm { awaitCancellation() }
        val loop = AgentLoopManager(llm, CoroutineScope(SupervisorJob() + Dispatchers.Default), transitionDelayMs = 0)
        assertTrue(loop.start("試験", ModelMode.AUTO, null, FakeDevice()))
        withTimeout(10_000) { loop.state.first { it.step == 1 } }
        loop.reset()
        assertEquals(AgentUiState(), loop.state.value)
        assertEquals(1, llm.released)
    }

    @Test
    fun stopsAfterFifteenSteps() {
        val device = FakeDevice()
        val state = runLoop(FakeLlm { if (it == 1) open else tapWifi }, device)
        assertEquals(15, state.step)
        assertEquals(15, device.performed.size)
    }

    @Test
    fun givesUpOnGarbageAndTellsModelWhy() {
        val device = FakeDevice()
        val llm = FakeLlm { "わかりません" }
        runLoop(llm, device)
        assertTrue(device.performed.isEmpty())
        assertTrue("LAST REPLY WAS REJECTED" in llm.prompts[1])
    }

    @Test
    fun doesNotPressRiskyButtonWithoutApproval() {
        val device = FakeDevice(approve = false).apply {
            app = "shop"
            extra = element("購入する", 500, 900)
        }
        runLoop(FakeLlm { """{"action":"tap","x":500,"y":900}""" }, device)
        assertTrue(device.performed.isEmpty())
    }

    @Test
    fun stopButtonHaltsWhileModelIsThinking() = runBlocking {
        val device = FakeDevice()
        val loop = AgentLoopManager(
            FakeLlm { awaitCancellation() },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transitionDelayMs = 0,
        )
        loop.start("Wi-Fiをオフ", ModelMode.AUTO, null, device)
        withTimeout(10_000) { loop.state.first { it.step == 1 } }
        loop.stop("テスト")
        assertFalse(loop.isRunning)
        assertEquals("停止しました", loop.state.value.status)
        assertTrue(device.performed.isEmpty())
    }
}
