package com.example.localagent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.SSLException
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 選べるオンラインAI。[note] は設定画面に出す、料金と向き。 */
data class OnlineModel(val id: String, val label: String, val note: String)

/**
 * オンラインAIの提供元。鍵はどれも本人が自分で作り、設定画面で入れる。
 * モデルの名前と料金は、2026年12月に各社の公式ページで確認したもの（100万トークンあたりの米ドル）。
 */
enum class OnlineProvider(
    val label: String,
    val company: String,
    val keyPage: String,
    val caution: String,
    val models: List<OnlineModel>,
) {
    GEMINI(
        "Gemini",
        "Google",
        "https://aistudio.google.com/apikey",
        "無料枠で使う間は、送った内容がGoogleの製品改善に使われます。支払いを設定したキーでは使われません。",
        listOf(
            OnlineModel("gemini-3.8-flash", "Gemini 3.8 Flash", "無料枠あり。はじめての人向け"),
            OnlineModel("gemini-4-argon", "Gemini 4 Argon", "高性能。有料（入力 $4 / 出力 $20）"),
            OnlineModel("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", "無料枠あり。軽くて速い"),
        ),
    ),
    CLAUDE(
        "Claude",
        "Anthropic",
        "https://platform.claude.com/keys/api-keys",
        "使った分だけ、Anthropicから料金がかかります。",
        listOf(
            OnlineModel("claude-opus-5-6", "Claude Opus 5.6", "高性能（入力 $4 / 出力 $20）"),
            OnlineModel("claude-fable-5-2", "Claude Fable 5.2", "いちばん高性能（入力 $8 / 出力 $40）"),
            OnlineModel("claude-sonnet-5-6", "Claude Sonnet 5.6", "性能と料金のつり合い（入力 $2 / 出力 $10）"),
            OnlineModel("claude-haiku-5-5", "Claude Haiku 5.5", "安くて速い（入力 $0.10 / 出力 $0.50から）"),
        ),
    ),
    OPENAI(
        "GPT",
        "OpenAI",
        "https://platform.openai.com/settings/organization/api-keys",
        "使った分だけ、OpenAIから料金がかかります。",
        listOf(
            OnlineModel("gpt-6.3-astra", "GPT-6.3 Astra", "いちばん高性能（入力 $8 / 出力 $40）"),
            OnlineModel("gpt-6.2-sol", "GPT-6.2 Sol", "性能と料金のつり合い（入力 $2 / 出力 $10）"),
            OnlineModel("gpt-6.1-terra", "GPT-6.1 Terra", "ふだん使い（入力 $1 / 出力 $5）"),
            OnlineModel("gpt-6-luna", "GPT-6 Luna", "安くて速い（入力 $0.10 / 出力 $0.50）"),
        ),
    ),
}

/** 今の設定で使う提供元、モデル、鍵。鍵が文字列に混ざらないよう、data class にはしない。 */
class OnlineChoice(val provider: OnlineProvider, val model: OnlineModel, val key: String)

/** 鍵が入っていないか、提供元に断られた。設定画面で入れ直せば直る。 */
class OnlineKeyException(message: String) : LlmUnavailableException(message)

/** 届いた1件の意味。 */
internal sealed interface OnlinePiece {
    data class Text(val text: String) : OnlinePiece

    /** 安全のための仕組みで、答えないと返された。 */
    data object Refused : OnlinePiece

    /** 長さの上限で途中まで。 */
    data object CutOff : OnlinePiece
    data object End : OnlinePiece
    data class Failed(val message: String) : OnlinePiece
}

/** 提供元ごとの、頼み方と返事の形。通信はせず、組み立てと読み取りだけを受け持つ。 */
internal interface OnlineWire {
    val host: String
    fun path(model: String): String
    fun headers(key: String): Map<String, String>
    fun body(model: String, request: LlmRequest, turns: List<ChatTurn>): JSONObject
    fun read(event: JSONObject): OnlinePiece?

    companion object {
        fun of(provider: OnlineProvider): OnlineWire = when (provider) {
            OnlineProvider.GEMINI -> GeminiWire
            OnlineProvider.CLAUDE -> ClaudeWire
            OnlineProvider.OPENAI -> OpenAiWire
        }

        /** 考える分も出力に数えられるので、見える返事より大きく取る。 */
        fun outputTokens(request: LlmRequest): Int = if (request.kind == TaskKind.CHAT) 16_000 else 8_000

        fun system(request: LlmRequest): String =
            request.system + if (request.facts.isEmpty()) "" else "\nFACTS: ${request.facts}"
    }
}

private fun messages(turns: List<ChatTurn>, assistant: String, wrap: (String) -> Pair<String, Any>): JSONArray {
    val array = JSONArray()
    turns.forEach { turn ->
        val (name, content) = wrap(turn.text)
        array.put(JSONObject().put("role", if (turn.fromUser) "user" else assistant).put(name, content))
    }
    return array
}

private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name)

internal object GeminiWire : OnlineWire {
    override val host = "https://generativelanguage.googleapis.com"
    override fun path(model: String) = "/v1beta/models/$model:streamGenerateContent?alt=sse"
    override fun headers(key: String) = mapOf("x-goog-api-key" to key)

    private fun parts(text: String) = JSONArray().put(JSONObject().put("text", text))

    override fun body(model: String, request: LlmRequest, turns: List<ChatTurn>): JSONObject {
        val config = JSONObject().put("maxOutputTokens", OnlineWire.outputTokens(request))
        // 1手ごとの判断は速さを優先し、会話ではモデルの標準に任せる
        if (request.kind != TaskKind.CHAT) config.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
        return JSONObject()
            .put("system_instruction", JSONObject().put("parts", parts(OnlineWire.system(request))))
            .put("contents", messages(turns, "model") { "parts" to parts(it) })
            .put("generationConfig", config)
    }

    override fun read(event: JSONObject): OnlinePiece? {
        event.optJSONObject("error")?.let { return OnlinePiece.Failed(it.text("message")) }
        if (event.optJSONObject("promptFeedback")?.text("blockReason").orEmpty().isNotEmpty()) return OnlinePiece.Refused
        val candidate = event.optJSONArray("candidates")?.optJSONObject(0) ?: return null
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = (0 until parts.length()).map(parts::getJSONObject)
            .filter { !it.optBoolean("thought") }.joinToString("") { it.text("text") }
        // 最後の1件には、文と終わりの理由が一緒に入っていることがある。文があれば先に受け取る
        if (text.isNotEmpty()) return OnlinePiece.Text(text)
        return end(candidate)
    }

    /** 文と一緒に届いた終わりの理由も読めるように、[read] とは分けておく。 */
    fun end(candidate: JSONObject): OnlinePiece? = when (candidate.text("finishReason")) {
        "" -> null
        "STOP" -> OnlinePiece.End
        "MAX_TOKENS" -> OnlinePiece.CutOff
        else -> OnlinePiece.Refused
    }
}

internal object ClaudeWire : OnlineWire {
    override val host = "https://api.anthropic.com"
    override fun path(model: String) = "/v1/messages"
    override fun headers(key: String) = mapOf("x-api-key" to key, "anthropic-version" to "2026-10-21")

    override fun body(model: String, request: LlmRequest, turns: List<ChatTurn>): JSONObject = JSONObject()
        .put("model", model)
        .put("max_tokens", OnlineWire.outputTokens(request))
        .put("system", OnlineWire.system(request))
        .put("messages", messages(turns, "assistant") { "content" to it })
        .put("output_config", JSONObject().put("effort", if (request.kind == TaskKind.CHAT) "medium" else "low"))
        .put("stream", true)

    override fun read(event: JSONObject): OnlinePiece? = when (event.text("type")) {
        "content_block_delta" -> event.optJSONObject("delta")
            ?.takeIf { it.text("type") == "text_delta" }?.let { OnlinePiece.Text(it.text("text")) }

        "message_delta" -> when (event.optJSONObject("delta")?.text("stop_reason")) {
            "refusal" -> OnlinePiece.Refused
            "max_tokens", "model_context_window_exceeded" -> OnlinePiece.CutOff
            else -> null
        }

        "message_stop" -> OnlinePiece.End
        "error" -> OnlinePiece.Failed(event.optJSONObject("error")?.text("message").orEmpty())
        else -> null
    }
}

internal object OpenAiWire : OnlineWire {
    override val host = "https://api.openai.com"
    override fun path(model: String) = "/v1/responses"
    override fun headers(key: String) = mapOf("Authorization" to "Bearer $key")

    override fun body(model: String, request: LlmRequest, turns: List<ChatTurn>): JSONObject = JSONObject()
        .put("model", model)
        .put("instructions", OnlineWire.system(request))
        .put("input", messages(turns, "assistant") { "content" to it })
        .put("max_output_tokens", OnlineWire.outputTokens(request))
        .put("reasoning", JSONObject().put("effort", if (request.kind == TaskKind.CHAT) "medium" else "low"))
        .put("stream", true)
        // 標準では返事が提供元に保存されるので、保存しないよう頼む
        .put("store", false)

    override fun read(event: JSONObject): OnlinePiece? = when (event.text("type")) {
        "response.output_text.delta" -> OnlinePiece.Text(event.text("delta"))
        "response.refusal.delta" -> OnlinePiece.Refused
        "response.completed" -> OnlinePiece.End
        "response.incomplete" -> {
            val reason = event.optJSONObject("response")?.optJSONObject("incomplete_details")?.text("reason")
            if (reason == "content_filter") OnlinePiece.Refused else OnlinePiece.CutOff
        }

        "response.failed" ->
            OnlinePiece.Failed(event.optJSONObject("response")?.optJSONObject("error")?.text("message").orEmpty())

        "error" -> OnlinePiece.Failed(event.text("message"))
        else -> null
    }
}

/**
 * オンラインAIを呼ぶ。「オンライン」を選んだときだけ使われ、端末の中のAIの代わりに自動で動くことはない。
 * 鍵は頼むときのヘッダーにだけ入れ、記録やエラーの文には出さない。
 */
class OnlineEngine(
    private val choice: () -> OnlineChoice?,
    private val onKeyRejected: (OnlineProvider) -> Unit = {},
    private val hostOverride: String? = null,
) {
    private class HttpFailure(val code: Int, val body: String, val retryAfterMs: Long?) : Exception()

    fun ensureReady(): String {
        val chosen = choice() ?: throw OnlineKeyException(NO_KEY)
        return "オンライン（${chosen.model.label}）"
    }

    /** 短い文を1つ送って、鍵とモデルが使えるかを確かめる。 */
    suspend fun check(): String {
        val reply = generate(
            LlmRequest(
                kind = TaskKind.LIGHT,
                mode = ModelMode.ONLINE,
                modelPath = null,
                system = "Reply with one short Japanese word.",
                maxOutputTokens = 64,
                buildPrompt = { "つながるかの確認です。「はい」とだけ答えてください。" },
                onPartial = { false },
            ),
        ) {}
        return "つながりました（${reply.elapsedMs / 100 / 10.0}秒）"
    }

    suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply {
        val chosen = choice() ?: throw OnlineKeyException(NO_KEY)
        val wire = OnlineWire.of(chosen.provider)
        val body = wire.body(chosen.model.id, request, conversation(request)).toString().toByteArray()
        val started = System.nanoTime()
        val limitMs = if (request.kind == TaskKind.CHAT) CHAT_TIMEOUT_MS else STEP_TIMEOUT_MS
        var attempt = 0
        while (true) {
            try {
                val text = withTimeout(limitMs) { exchange(chosen, wire, body, request.onPartial) }
                return LlmReply(text, "${chosen.model.label}（オンライン）", (System.nanoTime() - started) / 1_000_000)
            } catch (e: HttpFailure) {
                val waitMs = pause(e, attempt++) ?: throw explain(e, chosen)
                log("${chosen.provider.company}が混み合っているため、${(waitMs + 999) / 1_000}秒待ちます")
                delay(waitMs)
            } catch (e: TimeoutCancellationException) {
                throw LlmUnavailableException("${limitMs / 1_000}秒以内に返答がありませんでした")
            }
        }
    }

    /** 会話はやりとりの順のまま、操作は1つの長い頼みとして渡す。先頭と末尾はかならず本人の側にする。 */
    private fun conversation(request: LlmRequest): List<ChatTurn> {
        if (request.turns.isEmpty()) return listOf(ChatTurn(true, request.buildPrompt(PROMPT_BUDGET)))
        val kept = ArrayDeque<ChatTurn>()
        var used = 0
        for (turn in request.turns.asReversed()) {
            used += TokenEstimator.estimate(turn.text)
            if (kept.isNotEmpty() && used > CHAT_BUDGET) break
            val next = kept.firstOrNull()
            if (next != null && next.fromUser == turn.fromUser) {
                kept[0] = ChatTurn(turn.fromUser, turn.text + "\n" + next.text)
            } else {
                kept.addFirst(ChatTurn(turn.fromUser, TokenEstimator.clip(turn.text, CHAT_BUDGET)))
            }
        }
        while (kept.size > 1 && !kept.first().fromUser) kept.removeFirst()
        return kept
    }

    // region 通信

    private suspend fun exchange(
        chosen: OnlineChoice,
        wire: OnlineWire,
        body: ByteArray,
        onPartial: ((String) -> Boolean)?,
    ): String = withContext(Dispatchers.IO) {
        val connection = URL((hostOverride ?: wire.host) + wire.path(chosen.model.id)).openConnection() as HttpURLConnection
        suspendCancellableCoroutine { waiting ->
            // 停止ボタンで取り消されたら、読み取り中でも通信を切る。切る処理も通信なので別のスレッドで行う
            waiting.invokeOnCancellation { thread(name = "online-stop") { connection.disconnect() } }
            val result = try {
                Result.success(talk(connection, chosen, wire, body, onPartial) { waiting.isActive })
            } catch (e: Exception) {
                Result.failure(if (e is IOException) explain(e) else e)
            } finally {
                connection.disconnect()
            }
            waiting.resumeWith(result)
        }
    }

    private fun talk(
        connection: HttpURLConnection,
        chosen: OnlineChoice,
        wire: OnlineWire,
        body: ByteArray,
        onPartial: ((String) -> Boolean)?,
        isActive: () -> Boolean,
    ): String {
        connection.requestMethod = "POST"
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.useCaches = false
        // 別の場所へ回されたとき、鍵を付けたまま追いかけない
        connection.instanceFollowRedirects = false
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "text/event-stream")
        wire.headers(chosen.key).forEach(connection::setRequestProperty)
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }

        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            val text = connection.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
            throw HttpFailure(code, text, retryAfter(connection.getHeaderField("Retry-After"), text))
        }

        val written = StringBuilder()
        var cutOff = false
        var complete = false
        var stopped = false

        /** false を返したら、続きを読まずに終える。 */
        fun take(piece: OnlinePiece): Boolean {
            when (piece) {
                is OnlinePiece.Text -> {
                    written.append(piece.text)
                    val all = written.toString()
                    stopped = if (onPartial == null) ActionParser.firstJsonObject(all) != null else !onPartial(all)
                    return !stopped
                }

                OnlinePiece.CutOff -> cutOff = true
                OnlinePiece.End -> complete = true
                OnlinePiece.Refused -> throw LlmUnavailableException("${chosen.model.label}が、この内容には答えられないと返しました")
                is OnlinePiece.Failed ->
                    throw LlmUnavailableException("${chosen.provider.company}側のエラー: ${clean(piece.message, chosen.key)}")
            }
            return true
        }

        fun handle(data: String): Boolean {
            if (data.isEmpty() || data == "[DONE]") return true
            val event = try {
                JSONObject(data)
            } catch (e: JSONException) {
                return true
            }
            val piece = wire.read(event) ?: return true
            if (!take(piece)) return false
            if (wire === GeminiWire && piece is OnlinePiece.Text) {
                event.optJSONArray("candidates")?.optJSONObject(0)?.let(GeminiWire::end)?.let { return take(it) }
            }
            return true
        }

        try {
            connection.inputStream.bufferedReader().use { reader ->
                val data = StringBuilder()
                while (isActive()) {
                    val line = reader.readLine()
                    if (line == null || line.isEmpty()) {
                        val go = handle(data.toString())
                        data.clear()
                        if (!go || line == null) break
                    } else if (line.startsWith("data:")) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.substring(5).trimStart())
                    }
                }
            }
        } catch (e: IOException) {
            // 会話の途中で切れたときは、届いた分まで見せる
            if (onPartial == null || written.isBlank()) throw e
            return "$written\n\n（通信が途中で切れました）"
        }
        if (written.isBlank()) {
            throw LlmUnavailableException(if (cutOff) "考えるだけで長さの上限に達しました" else "返答が空でした")
        }
        return when {
            stopped || onPartial == null -> written.toString()
            cutOff -> "$written\n\n（長さの上限で、ここまでです）"
            !complete -> "$written\n\n（通信が途中で切れました）"
            else -> written.toString()
        }
    }

    // endregion

    // region エラーの説明

    /** 待てば通りそうなときの待ち時間。待っても無駄なら null。 */
    private fun pause(e: HttpFailure, attempt: Int): Long? {
        if (attempt >= MAX_RETRIES || e.code !in RETRYABLE || isSpent(e)) return null
        val wait = e.retryAfterMs ?: (3_000L shl (attempt * 2))
        return wait.takeIf { it <= MAX_WAIT_MS }
    }

    /** ヘッダーの秒数か、Googleが本文に入れる "retryDelay": "34s" を読む。 */
    private fun retryAfter(header: String?, body: String): Long? {
        val seconds = header?.trim()?.toDoubleOrNull()
            ?: Regex("\"retryDelay\"\\s*:\\s*\"([\\d.]+)s\"").find(body)?.groupValues?.get(1)?.toDoubleOrNull()
        return seconds?.let { (it * 1_000).toLong() + 500 }
    }

    private fun error(body: String): JSONObject? = try {
        JSONObject(body).optJSONObject("error")
    } catch (e: JSONException) {
        null
    }

    /** 残高か料金の上限が尽きている。待っても通らない。 */
    private fun isSpent(e: HttpFailure): Boolean {
        val error = error(e.body)
        return e.code == 402 || (e.code == 429 && listOf("code", "type").any { error?.text(it).orEmpty() in SPENT })
    }

    private fun explain(e: HttpFailure, chosen: OnlineChoice): LlmUnavailableException {
        val company = chosen.provider.company
        val error = error(e.body)
        val badKey = e.code == 401 || "API_KEY_INVALID" in e.body ||
            (e.code == 403 && chosen.provider == OnlineProvider.GEMINI)
        if (badKey) {
            onKeyRejected(chosen.provider)
            return OnlineKeyException("${company}に、APIキーが正しくないか使えないと返されました。設定で入れ直してください。")
        }
        return LlmUnavailableException(
            when {
                isSpent(e) -> "残高か、料金の上限が足りません。${company}の管理画面で確認してください"

                error?.text("status") == "FAILED_PRECONDITION" -> "このキーでは無料枠を使えません。${company}の管理画面で支払いの設定が必要です"
                e.code == 404 -> "このキーでは${chosen.model.label}を使えません。別のモデルを選んでください"
                e.code == 413 -> "送る内容が長すぎます"
                e.code == 429 -> "回数か料金の上限に達しました。時間をおくか、${company}の管理画面で確認してください"
                e.code >= 500 -> "${company}側が混み合っているか、止まっています"
                else -> "${company}のエラー ${e.code}: ${clean(error?.text("message").orEmpty(), chosen.key)}"
            },
        )
    }

    private fun explain(e: IOException): LlmUnavailableException = LlmUnavailableException(
        when (e) {
            is SocketTimeoutException -> "返答を待つ時間が過ぎました"
            is SSLException -> "安全な接続ができませんでした"
            else -> "インターネットにつながりませんでした"
        },
    )

    private fun clean(message: String, key: String): String =
        message.replace(key, "（キー）").lineSequence().firstOrNull().orEmpty().take(160).ifBlank { "理由は返されませんでした" }

    // endregion

    companion object {
        const val NO_KEY = "オンラインAIのAPIキーがまだ入っていません。設定で入れてください。"

        /** 画面の部品を、端末の中のAIより多く見せる。 */
        private const val PROMPT_BUDGET = 12_000
        private const val CHAT_BUDGET = 40_000
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 180_000
        private const val STEP_TIMEOUT_MS = 90_000L
        private const val CHAT_TIMEOUT_MS = 300_000L
        private const val MAX_RETRIES = 2
        private const val MAX_WAIT_MS = 65_000L
        private val RETRYABLE = setOf(429, 500, 502, 503, 504, 529)

        /** OpenAIが「待っても無駄」のときに返す名前。 */
        private val SPENT = setOf(
            "insufficient_quota",
            "credit_balance_exhausted",
            "organization_spend_limit_exceeded",
            "project_spend_limit_exceeded",
            "api_key_spend_limit_exceeded",
            "organization_usage_limit_exceeded",
        )
    }
}
