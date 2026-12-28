package com.example.localagent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun element(
    text: String = "",
    x: Int = 500,
    y: Int = 500,
    clickable: Boolean = true,
    editable: Boolean = false,
    description: String = "",
    viewId: String = "",
    checked: Boolean? = null,
    password: Boolean = false,
) = UiElement(
    text, description, viewId, "Button", x - 100, y - 40, x + 100, y + 40, clickable, editable, checked, password,
)

internal fun screen(vararg elements: UiElement, app: String = "com.android.settings", own: Boolean = false) =
    ScreenSnapshot(app, "", 1080, 2340, elements.toList(), canScroll = true, isAgentApp = own)

class AgentProtocolTest {
    private fun action(raw: String): AgentAction = when (val r = ActionParser.parse(raw)) {
        is ParseResult.Success -> r.action
        is ParseResult.Failure -> throw AssertionError(r.message)
    }

    @Test
    fun parsesEveryAction() {
        assertEquals(AgentAction.Tap(10, 20), action("""{"thought":"押す","action":"tap","x":10,"y":20}"""))
        assertEquals(
            AgentAction.InputText(1, 2, "着いた"),
            action("""{"action":"input_text","x":1,"y":2,"text":"着いた"}"""),
        )
        assertEquals(AgentAction.ScrollDown, action("""{"action":"scroll_down"}"""))
        assertEquals(AgentAction.Back, action("""{"action":"back"}"""))
        assertEquals(AgentAction.Home, action("""{"action":"home"}"""))
        assertEquals(
            AgentAction.LaunchApp("com.android.settings"),
            action("""{"action":"launch_app","packageName":"com.android.settings"}"""),
        )
        assertEquals(AgentAction.LongPress(3, 4), action("""{"action":"long_press","x":3,"y":4}"""))
        assertEquals(AgentAction.Enter, action("""{"action":"enter"}"""))
        assertEquals(AgentAction.ScrollUp, action("""{"action":"scroll_up"}"""))
        assertEquals(AgentAction.OpenSettings(SettingsPage.WIFI), action("""{"action":"open_settings","page":"wifi"}"""))
        assertEquals(AgentAction.SearchStore("Spotify"), action("""{"action":"search_store","query":"Spotify"}"""))
        assertEquals(AgentAction.Uninstall("a.b"), action("""{"action":"uninstall","packageName":"a.b"}"""))
        assertEquals(
            AgentAction.Change(SystemKey.BRIGHTNESS, "40"),
            action("""{"action":"set","name":"brightness","value":"40%"}"""),
        )
        assertEquals(AgentAction.Change(SystemKey.TORCH, "on"), action("""{"action":"set(flashlight, on)"}"""))
        assertEquals(AgentAction.Done("終わり"), action("""{"action":"done","reason":"終わり"}"""))
    }

    @Test
    fun toleratesWrappedAndFunctionStyleReplies() {
        assertEquals(AgentAction.Tap(540, 300), action("はい。\n```json\n{\"action\":\"tap(540, 300)\"}\n```"))
        assertEquals(AgentAction.Tap(5, 6), action("""{"action":{"name":"tap","args":{"x":5,"y":6}}}"""))
        assertEquals(AgentAction.Tap(7, 8), action("""{"action":"tap","xy":[7,8]} {"action":"back"}"""))
        assertEquals(
            AgentAction.InputText(1, 2, "a, b"),
            action("""{"action":"input_text(1, 2, 'a, b')"}"""),
        )
        assertEquals(AgentAction.Done("} を含む"), action("""{"action":"done","reason":"} を含む"}"""))
    }

    @Test
    fun rejectsBrokenReplies() {
        listOf("", "こんにちは", """{"action":"tap","x":1""", """{"action":"tap"}""", """{"action":"format"}""", "{}")
            .forEach { assertTrue(it, ActionParser.parse(it) is ParseResult.Failure) }
    }

    @Test
    fun snapsTapToNearestElementAndRejectsEmptyAreas() {
        val s = screen(element("Wi-Fi", 500, 500))
        val ok = ActionValidator.validate(AgentAction.Tap(500, 560), s, emptyList()) as Validation.Ok
        assertEquals(AgentAction.Tap(500, 500), ok.action)
        assertTrue(ActionValidator.validate(AgentAction.Tap(500, 1500), s, emptyList()) is Validation.Rejected)
        assertTrue(ActionValidator.validate(AgentAction.Tap(5000, 10), s, emptyList()) is Validation.Rejected)
    }

    @Test
    fun protectsOwnScreenPasswordsAndUnknownApps() {
        val own = screen(element("実行"), own = true)
        assertTrue(ActionValidator.validate(AgentAction.Tap(500, 500), own, emptyList()) is Validation.Rejected)
        val secret = screen(element("", editable = true, password = true))
        assertTrue(
            ActionValidator.validate(AgentAction.InputText(500, 500, "x"), secret, emptyList()) is Validation.Rejected,
        )
        val apps = listOf(AppEntry("LINE", "jp.naver.line.android"))
        val ok = ActionValidator.validate(AgentAction.LaunchApp("line"), own, apps) as Validation.Ok
        assertEquals(AgentAction.LaunchApp("jp.naver.line.android"), ok.action)
        assertTrue(ActionValidator.validate(AgentAction.LaunchApp("com.nope"), own, apps) is Validation.Rejected)
    }

    @Test
    fun asksBeforeRiskyTapsOnly() {
        val tap = AgentAction.Tap(500, 500)
        assertNotNull(RiskGuard.confirmationLabel(tap, element("購入する")))
        assertNotNull(RiskGuard.confirmationLabel(tap, element("Delete")))
        assertNull(RiskGuard.confirmationLabel(tap, element("購入履歴")))
        assertNull(RiskGuard.confirmationLabel(tap, element("Wi-Fi")))
        assertNull(RiskGuard.confirmationLabel(AgentAction.Back, null))
        assertNotNull(RiskGuard.confirmationLabel(tap, element("インストール")))
        assertNotNull(RiskGuard.confirmationLabel(tap, element("許可")))
        assertNull(RiskGuard.confirmationLabel(tap, element("インストール済みのアプリ")))
        assertNotNull(RiskGuard.confirmationMessage(AgentAction.Uninstall("a.b"), null, emptyList()))
    }

    @Test
    fun screenJsonStaysInsideBudgetAndKeepsRelevantElement() {
        val many = (0 until 120).map { element("設定項目その$it", 500, 20 * it, viewId = "row_$it") } +
            element("Wi-Fi", 500, 2300, checked = true)
        val json = screen(*many.toTypedArray()).toPromptJson("Wi-Fiをオフにして", 400)
        assertTrue(TokenEstimator.estimate(json) <= 400)
        val root = JSONObject(json)
        assertTrue(root.getInt("omitted") > 0)
        val ui = root.getJSONArray("ui")
        val wifi = (0 until ui.length()).map { ui.getJSONObject(it) }.first { it.optString("t") == "Wi-Fi" }
        assertEquals(1, wifi.getInt("on"))
        assertEquals(500, wifi.getJSONArray("xy").getInt(0))
    }

    @Test
    fun wholeStepPromptFitsSmallContext() {
        val many = (0 until 200).map { element("とても長い名前の項目 $it です", 500, 10 * it) }
        val prompt = PromptBuilder.step(
            goal = "設定アプリを開いてWi-Fiをオフにして".repeat(20),
            plan = List(5) { "とても長い手順の説明".repeat(10) },
            apps = List(6) { AppEntry("アプリ$it", "com.example.very.long.name$it") },
            history = List(14) { "$it tap(500, 500) 「なにかのボタン」 -> ok / screen changed" },
            step = 15,
            maxSteps = 15,
            screen = screen(*many.toTypedArray()),
            correction = "座標がありません".repeat(20),
            budget = 700,
        )
        assertTrue("${TokenEstimator.estimate(prompt)}", TokenEstimator.estimate(prompt) <= 720)
        assertTrue(prompt.endsWith("JSON:"))
        assertTrue("最新の履歴が残る", "13 tap" in prompt)
    }

    @Test
    fun readsPlanAndPicksNamedApp() {
        assertEquals(listOf("設定を開く", "Wi-Fiを切る"), PromptBuilder.parsePlan("""{"plan":["設定を開く","Wi-Fiを切る"]}"""))
        assertTrue(PromptBuilder.parsePlan("だめ").isEmpty())
        val apps = listOf(AppEntry("カメラ", "cam"), AppEntry("LINE", "line"), AppEntry("設定", Relevance.SETTINGS_PACKAGE))
        assertEquals("line", Relevance.selectApps("LINEで送って", apps, 3).first().packageName)
        assertFalse(Relevance.selectApps("LINEで送って", apps, 3).any { it.packageName == "cam" })
    }
}
