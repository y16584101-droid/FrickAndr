package com.example.localagent

import java.io.File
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

private class FakePhone(private val need: Need? = null) : Phone {
    val changes = mutableListOf<Pair<SystemKey, String>>()
    val opened = mutableListOf<AgentAction>()

    override suspend fun apps() = listOf(
        AppEntry("設定", "com.android.settings"),
        AppEntry("LINE", "jp.naver.line.android"),
        AppEntry("YouTube", "com.google.android.youtube"),
        AppEntry("YouTube Music", "com.google.android.apps.youtube.music"),
    )

    override fun change(key: SystemKey, value: String): PhoneResult {
        if (need != null) return PhoneResult(false, need.title, need)
        changes += key to value
        return PhoneResult(true, key.describe(value))
    }

    override fun open(action: AgentAction): PhoneResult {
        opened += action
        return PhoneResult(true, "開きました")
    }

    override fun facts() = "now 2027-01-01 (金) 09:00; battery 80%"
}

class ChatManagerTest {
    private val file: File = File.createTempFile("chat", ".json").apply { delete() }

    private fun chat(llm: LlmGateway, phone: Phone = FakePhone(), device: AgentDevice? = FakeDevice(), hasModel: Boolean = false): ChatManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return ChatManager(
            llm = llm,
            loop = AgentLoopManager(llm, scope, transitionDelayMs = 0),
            phone = phone,
            device = { device },
            choice = { ModelChoice(ModelMode.AUTO, null, hasModel) },
            store = ChatStore(file),
            scope = scope,
        )
    }

    private fun ChatManager.ask(text: String, ask: Ask = Ask.AUTO): List<ChatItem> = runBlocking {
        assertTrue(send(text, ask))
        withTimeout(10_000) { state.first { !it.busy } }.items
    }

    private val noModel = FakeLlm { throw LlmUnavailableException("ありません") }

    @Test
    fun answersQuestionsAndRemembersTheConversation() {
        val llm = FakeLlm { listOf("東京です。", "およそ1400万人です。")[it - 1] }
        val chat = chat(llm)
        assertEquals("東京です。", (chat.ask("日本の首都はどこ？").last() as ChatItem.Answer).text)
        val items = chat.ask("そこの人口は？")
        assertEquals(4, items.size)
        assertFalse((items.last() as ChatItem.Answer).writing)
        assertTrue("東京です。" in llm.prompts.last())
        assertEquals("開き直しても会話が残る", items, chat(llm).state.value.items)
    }

    @Test
    fun changesSettingsInstantlyWithoutModel() {
        val phone = FakePhone()
        val item = chat(noModel, phone).ask("明るさを40%にして").last()
        assertEquals(listOf(SystemKey.BRIGHTNESS to "40"), phone.changes)
        assertEquals("明るさを40%にしました", (item as ChatItem.Changed).text)
    }

    @Test
    fun modelCanDecideToOperateThePhone() {
        val llm = FakeLlm {
            when (it) {
                1 -> PromptBuilder.OPERATE
                2 -> """{"action":"launch_app","packageName":"com.android.settings"}"""
                else -> """{"action":"done","reason":"できました"}"""
            }
        }
        val items = chat(llm).ask("家族に今から帰るって伝えといて")
        assertEquals("合図の文字は会話に残らない", 2, items.size)
        val run = items.last() as ChatItem.Run
        assertEquals(Outcome.DONE, run.outcome)
        assertEquals("できました", run.status)
        assertEquals(listOf("「設定」を開く"), run.steps)
    }

    @Test
    fun talkModeNeverTouchesThePhone() {
        val phone = FakePhone()
        val items = chat(FakeLlm { "ライトをつけるには…" }, phone).ask("ライトをつけて", Ask.TALK)
        assertTrue(phone.changes.isEmpty())
        assertTrue(items.last() is ChatItem.Answer)
    }

    @Test
    fun explainsWhatIsMissingAndRetries() {
        val noAccess = chat(noModel, device = null).ask("Spotifyをインストールして").last() as ChatItem.Missing
        assertEquals(Need.ACCESSIBILITY, noAccess.need)
        file.delete()
        val noWrite = chat(noModel, FakePhone(Need.WRITE_SETTINGS)).ask("自動回転をオフにして").last() as ChatItem.Missing
        assertEquals(Need.WRITE_SETTINGS, noWrite.need)
        file.delete()
        val chat = chat(FakeLlm { if (it == 1) throw LlmUnavailableException("まだ") else "はい" })
        val missing = chat.ask("こんにちは").last() as ChatItem.Missing
        assertEquals(Need.MODEL, missing.need)
        chat.retry(missing)
        val items = runBlocking { withTimeout(10_000) { chat.state.first { !it.busy } } }.items
        assertEquals("はい", (items.last() as ChatItem.Answer).text)
        assertEquals("頼みは1つのまま", 2, items.size)
    }

    /** モデルがあるのに動かないときは、置き場所の案内ではなく理由を見せ、開き直しても頼みをやり直せる。 */
    @Test
    fun explainsWhyAnExistingModelFailed() {
        val missing = chat(noModel, hasModel = true).ask("こんにちは").last() as ChatItem.Missing
        assertEquals(Need.MODEL_FAILED, missing.need)
        assertTrue(missing.detail, "ありません" in missing.detail)
        assertEquals(missing, chat(noModel).state.value.items.last())
    }

    @Test
    fun stopAndClearWorkWhileThinking() = runBlocking {
        val chat = chat(FakeLlm { awaitCancellation() })
        chat.send("長い話をして")
        withTimeout(10_000) { chat.state.first { it.items.lastOrNull() is ChatItem.Answer } }
        chat.stop("テスト")
        assertEquals(1, withTimeout(10_000) { chat.state.first { !it.busy } }.items.size)
        chat.send("もう1つ")
        chat.clear()
        assertEquals(ChatUiState(), chat.state.value)
        assertFalse(file.exists())
    }

    @Test
    fun sortsEverydayRequests() {
        val apps = runBlocking { FakePhone().apps() }
        fun sort(text: String) = RequestSorter.sort(text, apps)
        fun changed(key: SystemKey, value: String) = Request.Change(key, value)

        assertEquals(changed(SystemKey.TORCH, "on"), sort("ライトをつけて"))
        assertEquals(changed(SystemKey.TORCH, "off"), sort("懐中電灯消して"))
        assertEquals(changed(SystemKey.BRIGHTNESS, "100"), sort("画面の明るさを最大にして"))
        assertEquals(changed(SystemKey.BRIGHTNESS, "auto"), sort("明るさを自動にして"))
        assertEquals(changed(SystemKey.VOLUME, "30"), sort("音量３０にして"))
        assertEquals(changed(SystemKey.RINGER, "vibrate"), sort("マナーモードにして"))
        assertEquals(changed(SystemKey.RINGER, "normal"), sort("マナーモードをオフにして"))
        assertEquals(changed(SystemKey.DND, "on"), sort("おやすみモードをオンにして"))
        assertEquals(changed(SystemKey.ROTATE, "off"), sort("画面の自動回転を切って"))
        assertEquals(changed(SystemKey.TIMER, "210"), sort("3分半のタイマー"))
        assertEquals(changed(SystemKey.ALARM, "06:30"), sort("明日の朝6時半に起こして"))
        assertEquals(changed(SystemKey.ALARM, "19:05"), sort("午後7時5分にアラーム"))
        assertEquals(changed(SystemKey.FONT, "120"), sort("文字の大きさを120%にして"))
        assertEquals(changed(SystemKey.PANEL, "notifications"), sort("通知を見せて"))
        assertEquals(changed(SystemKey.LOCK, "now"), sort("画面をロックして"))

        assertEquals(
            Request.Operate(Shortcut(AgentAction.OpenSettings(SettingsPage.WIFI), false, SettingsPage.WIFI)),
            sort("Wi-Fiをオフにして"),
        )
        assertEquals(Request.Operate(Shortcut(AgentAction.SearchStore("spotify"))), sort("Spotifyをインストールして"))
        assertEquals(AgentAction.Uninstall("jp.naver.line.android"), (sort("LINEを削除して") as Request.Open).action)
        assertEquals(AgentAction.LaunchApp("com.google.android.youtube"), (sort("ユーチューブ開いて") as? Request.Open ?: sort("youtube開いて") as Request.Open).action)
        assertEquals(AgentAction.OpenSettings(SettingsPage.BLUETOOTH), (sort("Bluetoothの設定を開いて") as Request.Open).action)

        listOf("Wi-Fiをオフにする方法を教えて", "ライトって何？", "夕飯のメニューを3つ考えて", "この文章を英語に翻訳して", "アラームの仕組みとは")
            .forEach { assertEquals(it, Request.Talk, sort(it)) }
        listOf("この写真を削除して", "お腹すいた", "母に電話して").forEach { assertEquals(it, Request.Unsure, sort(it)) }
    }

    @Test
    fun readsMarkdownTheModelWrites() {
        val blocks = RichTextParser.parse("## 案\n1. **カレー**: 早い\n* 魚\n\n本文\n```\nval a = 1\n")
        assertEquals(
            listOf(
                Block.Heading("案"),
                Block.Bullet("1.", "**カレー**: 早い"),
                Block.Bullet("・", "魚"),
                Block.Paragraph("本文"),
                Block.Code("val a = 1\n"),
            ),
            blocks,
        )
        assertEquals("カレー: 早い", RichTextParser.inline("**カレー**: 早い").text)
        assertEquals("書きかけ", RichTextParser.inline("**書きかけ").text)
    }
}
