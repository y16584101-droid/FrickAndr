package com.example.localagent

import java.text.Normalizer

/**
 * LLMより先に実行する近道。
 * [first] を行い、[switchTo] があれば、開いたページのスイッチをその状態にそろえて終わる。
 */
data class Shortcut(val first: AgentAction, val switchTo: Boolean? = null, val page: SettingsPage? = null)

/** 入力された文を、何として扱うか。 */
sealed interface Request {
    /** 質問、文章づくり、相談など。会話で答える。 */
    data object Talk : Request

    /** 1回の書き換えで終わること。LLMを使わず、すぐに行う。 */
    data class Change(val key: SystemKey, val value: String) : Request

    /** アプリや設定ページを開くだけのこと。LLMを使わず、すぐに行う。 */
    data class Open(val action: AgentAction, val message: String) : Request

    /** 画面を見ながら進めること。 */
    data class Operate(val shortcut: Shortcut?) : Request

    /** 文だけでは決められない。LLMに見分けてもらう。 */
    data object Unsure : Request
}

/**
 * よくある言い方を、LLMに頼らず見分ける。
 * 「ライトつけて」のような頼みがモデルなしでも一瞬で終わり、質問が操作と間違われない。
 */
object RequestSorter {
    private const val ASK = "(?:して|してください|してくれる|してほしい|しといて|しておいて|お願い|する)?"
    private val HOW_TO = Regex("方法|やり方|手順|とは|って何|ってなに|何ですか|なぜ|どうして|どうやって|どうすれば|どうしたら|違い|教えて|説明して|おすすめ|考えて|書いて|訳して|翻訳|要約")
    private val TURN_ON = Regex("(?:オン|on|有効)に|つけて|付けて|点けて|入れて|オンに$|つける$")
    private val TURN_OFF = Regex("(?:オフ|off|無効)に|消して|切って|けして|きって|オフに$|消す$|切る$|止めて")
    private val INSTALL = Regex("^(.{1,40}?)(?:の?アプリ)?(?:を|って|も)?(?:インストール|ダウンロード)$ASK[。!]?$")
    private val STORE = Regex("^(?:playストア|プレイストア|ストア)で(.{1,40}?)(?:を)?(?:探して|検索して|さがして|検索)[。!]?$")
    private val UNINSTALL = Regex("^(.{1,40}?)(?:の?アプリ)?(?:を|も)?(?:アンインストール|削除|消)(?:して|してください|しといて|す)?[。!]?$")
    private val OPEN = Regex("^(.{1,40}?)(?:の?アプリ)?(?:を|も)?(?:開いて|ひらいて|起動して|立ち上げて|開く|起動)(?:ください)?[。!]?$")
    private val TOUCH = Regex("タップして|押して|スクロールして|長押しして|(?:開いて|ひらいて|起動して).+")
    private val DIGITS = Regex("\\d{1,3}")
    private val DURATION = Regex("(\\d{1,3})(時間|分|秒)(半)?")
    private val CLOCK = Regex("(午前|午後|朝|夜|夕方)?(\\d{1,2})(?:時(半|(\\d{1,2})分)?|:(\\d{2}))")

    fun sort(input: String, apps: List<AppEntry>): Request {
        val text = Normalizer.normalize(input, Normalizer.Form.NFKC).trim().lowercase()
        if (text.isEmpty()) return Request.Talk
        if (HOW_TO.containsMatchIn(text)) return Request.Talk
        if (text.length > MAX_COMMAND) return Request.Unsure

        change(text)?.let { return it }
        install(text)?.let { return it }
        uninstall(text, apps)?.let { return it }
        switch(text)?.let { return it }
        openOnly(text, apps)?.let { return it }
        return if (TOUCH.containsMatchIn(text)) Request.Operate(null) else Request.Unsure
    }

    private fun onOff(text: String): Boolean? = when {
        TURN_OFF.containsMatchIn(text) -> false
        TURN_ON.containsMatchIn(text) -> true
        else -> null
    }

    private fun change(text: String): Request.Change? {
        fun make(key: SystemKey, value: String?) = value?.let(key::normalize)?.let { Request.Change(key, it) }
        fun switchOf(key: SystemKey) = make(key, onOff(text)?.let { if (it) "on" else "off" })
        val level = when {
            Regex("最大|いっぱい|マックス|max").containsMatchIn(text) -> "100"
            Regex("最小|最低").containsMatchIn(text) -> "0"
            Regex("半分").containsMatchIn(text) -> "50"
            else -> DIGITS.find(text)?.value
        }
        return when {
            Regex("ライト|懐中電灯").containsMatchIn(text) && "ハイライト" !in text -> switchOf(SystemKey.TORCH)
            Regex("明るさ|輝度").containsMatchIn(text) ->
                make(SystemKey.BRIGHTNESS, if ("自動" in text) "auto" else level)

            Regex("サイレント|消音|ミュート").containsMatchIn(text) ->
                make(SystemKey.RINGER, if (onOff(text) == false) "normal" else "silent")

            Regex("マナーモード|バイブ").containsMatchIn(text) ->
                make(SystemKey.RINGER, if (onOff(text) == false) "normal" else "vibrate")

            "おやすみモード" in text -> switchOf(SystemKey.DND)
            "音量" in text -> make(SystemKey.VOLUME, level)
            "回転" in text -> switchOf(SystemKey.ROTATE)
            Regex("(?:文字|フォント).*(?:大きさ|サイズ)").containsMatchIn(text) -> make(SystemKey.FONT, DIGITS.find(text)?.value)
            "タイマー" in text -> make(SystemKey.TIMER, seconds(text))
            Regex("アラーム|目覚まし").containsMatchIn(text) && onOff(text) != false || "起こして" in text ->
                make(SystemKey.ALARM, clock(text))

            Regex("画面.*(?:消える|消灯|オフ)まで").containsMatchIn(text) -> make(SystemKey.TIMEOUT, seconds(text))
            Regex("^(?:画面を?)?ロック(?:して|かけて)?。?$").matches(text) -> make(SystemKey.LOCK, "now")
            Regex("^(?:スクショ|スクリーンショット)(?:を?(?:撮って|とって|撮る))?。?$").matches(text) ->
                make(SystemKey.SCREENSHOT, "now")

            Regex("^通知(?:パネル)?を?(?:見せて|見る|開いて|出して)。?$").matches(text) -> make(SystemKey.PANEL, "notifications")
            Regex("^クイック(?:設定)?(?:パネル)?を?(?:見せて|開いて|出して)。?$").matches(text) -> make(SystemKey.PANEL, "quick")
            Regex("^(?:最近使ったアプリ|履歴)を?(?:見せて|開いて|出して)。?$").matches(text) -> make(SystemKey.PANEL, "recents")
            Regex("次の曲").containsMatchIn(text) -> make(SystemKey.MEDIA, "next")
            Regex("前の曲").containsMatchIn(text) -> make(SystemKey.MEDIA, "previous")
            Regex("^(?:音楽|曲)を?(?:止めて|とめて|停止して|一時停止して)。?$").matches(text) -> make(SystemKey.MEDIA, "pause")
            Regex("^(?:音楽|曲)を?(?:流して|再生して|かけて)。?$").matches(text) -> make(SystemKey.MEDIA, "play")
            else -> null
        }
    }

    private fun seconds(text: String): String? {
        val parts = DURATION.findAll(text).toList()
        if (parts.isEmpty()) return null
        return parts.sumOf { m ->
            val (amount, unit, half) = m.destructured
            val size = when (unit) {
                "時間" -> 3_600
                "分" -> 60
                else -> 1
            }
            amount.toInt() * size + if (half.isNotEmpty()) size / 2 else 0
        }.toString()
    }

    private fun clock(text: String): String? {
        val m = CLOCK.find(text) ?: return null
        val (part, hourText, half, minuteText, colon) = m.destructured
        var hour = hourText.toInt()
        if (part in setOf("午後", "夜", "夕方") && hour in 1..11) hour += 12
        val minute = when {
            half == "半" -> 30
            minuteText.isNotEmpty() -> minuteText.toInt()
            colon.isNotEmpty() -> colon.toInt()
            else -> 0
        }
        return "$hour:${minute.toString().padStart(2, '0')}"
    }

    private fun install(text: String): Request? {
        if ("アンインストール" in text) return null
        val query = (INSTALL.find(text) ?: STORE.find(text))?.groupValues?.get(1)?.trim().orEmpty()
        if (query.isEmpty() || query in VAGUE) return null
        return Request.Operate(Shortcut(AgentAction.SearchStore(query)))
    }

    private fun uninstall(text: String, apps: List<AppEntry>): Request? {
        val name = UNINSTALL.find(text)?.groupValues?.get(1) ?: return null
        val app = match(name, apps) ?: return null
        return Request.Open(AgentAction.Uninstall(app.packageName), "「${app.label}」を消す確認画面を開きました。OKを押すと消えます。")
    }

    private fun switch(text: String): Request? {
        val page = SettingsPage.entries.firstOrNull { p -> p in SWITCHES && p.words.any { it in text } } ?: return null
        val on = onOff(text) ?: return null
        // 「〜して、そのあと…」のような続きがあれば、LLMに任せる
        if (Regex("(?:して|切って|消して|つけて|オンに|オフに).{4,}$").containsMatchIn(text)) return Request.Operate(null)
        return Request.Operate(Shortcut(AgentAction.OpenSettings(page), on, page))
    }

    private fun openOnly(text: String, apps: List<AppEntry>): Request? {
        val name = OPEN.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val page = SettingsPage.entries.firstOrNull { p ->
            p != SettingsPage.MAIN && p.words.any { name == it || name == "${it}の設定" || name == "${it}設定" || name == "${it}設定画面" }
        }
        if (page != null) {
            val action = AgentAction.OpenSettings(page)
            return Request.Open(action, "設定の「${page.label}」を開きました。")
        }
        match(name, apps)?.let {
            return Request.Open(AgentAction.LaunchApp(it.packageName), "${it.label}を開きました。")
        }
        return if (name in setOf("設定", "設定アプリ", "設定画面")) {
            Request.Open(AgentAction.OpenSettings(SettingsPage.MAIN), "設定を開きました。")
        } else {
            null
        }
    }

    /** 名前が同じアプリを探す。なければ、片方がもう片方を含む1つだけのアプリにする。 */
    private fun match(name: String, apps: List<AppEntry>): AppEntry? {
        val wanted = key(name)
        if (wanted.length < 2) return null
        apps.firstOrNull { key(it.label) == wanted }?.let { return it }
        return apps.filter { val k = key(it.label); k.length >= 3 && (k in wanted || wanted in k) }.singleOrNull()
    }

    /** ひらがな、カタカナ、大文字小文字、空白の違いをなくす。 */
    private fun key(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase()
        .filterNot { it.isWhitespace() || it in "・-_" }
        .map { if (it in 'ぁ'..'ゖ') it + 0x60 else it }
        .joinToString("")

    private const val MAX_COMMAND = 60
    private val VAGUE = setOf("アプリ", "これ", "それ", "あれ", "何か", "なにか")
    private val SWITCHES = setOf(
        SettingsPage.WIFI, SettingsPage.BLUETOOTH, SettingsPage.AIRPLANE, SettingsPage.LOCATION, SettingsPage.NFC,
    )
}
