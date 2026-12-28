package com.example.localagent

import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 入力欄のそばで選ぶ、頼み方。 */
enum class Ask(val label: String, val description: String) {
    AUTO("おまかせ", "話すか操作するかを、内容から選びます"),
    TALK("話す", "スマホには触れず、会話だけで答えます"),
    OPERATE("操作", "かならずスマホを操作します"),
}

/** 会話に並ぶ1項目。 */
sealed interface ChatItem {
    val id: Long

    data class User(override val id: Long, val text: String) : ChatItem

    /** AIの返事。[text] が空で [writing] なら、まだ考えている。 */
    data class Answer(
        override val id: Long,
        val text: String,
        val writing: Boolean = false,
        val status: String = "",
        val engine: String = "",
    ) : ChatItem

    /** その場で終わった書き換え。 */
    data class Changed(override val id: Long, val text: String, val success: Boolean) : ChatItem

    /** スマホを操作している、または操作した記録。 */
    data class Run(
        override val id: Long,
        val goal: String,
        val running: Boolean,
        val step: Int,
        val status: String,
        val steps: List<String>,
        val outcome: Outcome,
    ) : ChatItem

    /** 許可やモデルが足りない。そろったら [request] をやり直せる。 */
    data class Missing(override val id: Long, val need: Need, val detail: String, val request: String, val ask: Ask) : ChatItem
}

data class ChatUiState(val items: List<ChatItem> = emptyList(), val busy: Boolean = false)

/** [available] は、読み込めるモデルのファイルが1つでもあるか。 */
data class ModelChoice(val mode: ModelMode, val path: String?, val available: Boolean = false)

/** 会話、すぐ終わる書き換え、画面の操作を、1つの入力欄から受け持つ。 */
class ChatManager(
    private val llm: LlmGateway,
    private val loop: AgentLoopManager,
    private val phone: Phone,
    private val device: () -> AgentDevice?,
    private val choice: () -> ModelChoice,
    private val store: ChatStore,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var nextId = 1L

    init {
        val saved = store.load()
        nextId = (saved.maxOfOrNull { it.id } ?: 0L) + 1
        _state.value = ChatUiState(saved)
    }

    /**
     * 文を1つ受け取る。すでに動いているときは何もせず false。
     * [bringToFront] は、画面を出さないと使えないモデルしかないときに呼ぶ（呼び出しパネル用）。
     */
    @Synchronized
    fun send(text: String, ask: Ask = Ask.AUTO, bringToFront: (suspend () -> Unit)? = null): Boolean {
        val request = text.trim()
        if (request.isEmpty() || _state.value.busy || loop.isRunning) return false
        add(ChatItem.User(newId(), request))
        begin(request, ask, bringToFront)
        return true
    }

    /** 足りなかったものがそろったあとに、同じ頼みをやり直す。 */
    @Synchronized
    fun retry(item: ChatItem.Missing) {
        if (_state.value.busy || loop.isRunning) return
        _state.update { s -> s.copy(items = s.items.filter { it.id != item.id }) }
        begin(item.request, item.ask, null)
    }

    private fun begin(request: String, ask: Ask, bringToFront: (suspend () -> Unit)?) {
        _state.update { it.copy(busy = true) }
        job = scope.launch {
            try {
                handle(request, ask, bringToFront)
            } finally {
                settle()
            }
        }
    }

    /** 書きかけの返事も、画面の操作も、その場で止める。 */
    fun stop(reason: String) {
        if (loop.isRunning) loop.stop(reason) else job?.cancel()
    }

    /** 会話を消して、最初の画面に戻す。モデルや許可はそのまま。 */
    suspend fun clear() {
        stop("新しい会話")
        job?.join()
        _state.value = ChatUiState()
        withContext(Dispatchers.IO) { store.save(emptyList()) }
    }

    private suspend fun handle(request: String, ask: Ask, bringToFront: (suspend () -> Unit)?) {
        val sorted = if (ask == Ask.TALK) Request.Talk else RequestSorter.sort(request, phone.apps())
        when (sorted) {
            is Request.Change -> {
                val result = phone.change(sorted.key, sorted.value)
                report(result, request, ask, result.message)
            }

            is Request.Open -> {
                val result = phone.open(sorted.action)
                report(result, request, ask, if (result.success) sorted.message else result.message)
            }

            is Request.Operate -> operate(request, ask, sorted.shortcut)
            Request.Talk, Request.Unsure ->
                if (ask == Ask.OPERATE) operate(request, ask, null) else talk(request, ask, sorted == Request.Unsure, bringToFront)
        }
    }

    private fun report(result: PhoneResult, request: String, ask: Ask, message: String) = add(
        if (result.need != null) {
            ChatItem.Missing(newId(), result.need, result.need.reason, request, ask)
        } else {
            ChatItem.Changed(newId(), message, result.success)
        },
    )

    // region 会話

    private suspend fun talk(request: String, ask: Ask, mayOperate: Boolean, bringToFront: (suspend () -> Unit)?) {
        // やり直しのときは、あとの会話ではなく、この頼みに答える
        val asked = ChatTurn(true, request)
        val turns = turns().let { if (it.lastOrNull() == asked) it else it + asked }
        val id = newId()
        add(ChatItem.Answer(id, "", writing = true, status = if (choice().mode == ModelMode.ONLINE) "オンラインで考えています" else "考えています"))
        val chosen = choice()
        val online = chosen.mode == ModelMode.ONLINE
        if (bringToFront != null && !llm.worksInBackground(chosen.mode)) bringToFront()

        val system = PromptBuilder.chatSystem(mayOperate, online)
        var wantsOperation = false
        try {
            llm.beginRun()
            val reply = llm.generate(
                LlmRequest(
                    kind = TaskKind.CHAT,
                    mode = chosen.mode,
                    modelPath = chosen.path,
                    system = system,
                    maxOutputTokens = CHAT_OUTPUT_TOKENS,
                    buildPrompt = { budget -> PromptBuilder.chat(turns, phone.facts(), budget) },
                    onPartial = { raw ->
                        val text = clean(raw)
                        when {
                            mayOperate && isOperateMark(text) -> {
                                wantsOperation = true
                                false
                            }

                            // 合図の途中かもしれない間は、まだ見せない
                            mayOperate && couldBecomeOperateMark(text) -> true
                            else -> {
                                editAnswer(id) { it.copy(text = text) }
                                true
                            }
                        }
                    },
                    turns = turns,
                    facts = phone.facts(),
                ),
            ) { status -> editAnswer(id) { if (it.text.isEmpty()) it.copy(status = status) else it } }

            val text = clean(reply.text)
            if (wantsOperation || (mayOperate && isOperateMark(text))) {
                remove(id)
                operate(request, ask, null)
            } else {
                editAnswer(id) { it.copy(text = text, writing = false, engine = reply.engine) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmUnavailableException) {
            remove(id)
            loop.note(LogKind.ERROR, "モデルを使えません: ${e.message}")
            val need = when {
                e is OnlineKeyException -> Need.ONLINE_KEY
                online || chosen.available -> Need.MODEL_FAILED
                else -> Need.MODEL
            }
            val detail = when {
                online -> e.message.orEmpty()
                need == Need.MODEL_FAILED -> "${need.reason}\n理由: ${e.message}"
                else -> need.reason
            }
            add(ChatItem.Missing(newId(), need, detail, request, ask))
        }
    }

    /** LLMに見せる、これまでのやりとり。 */
    private fun turns(): List<ChatTurn> = _state.value.items.mapNotNull {
        when (it) {
            is ChatItem.User -> ChatTurn(true, it.text)
            is ChatItem.Answer -> ChatTurn(false, it.text).takeIf { turn -> turn.text.isNotBlank() }
            is ChatItem.Changed -> ChatTurn(false, it.text)
            is ChatItem.Run -> ChatTurn(false, it.status)
            is ChatItem.Missing -> null
        }
    }.takeLast(MAX_TURNS)

    private fun clean(raw: String): String = raw.trimStart().removePrefix("ASSISTANT:").trimStart()

    private fun isOperateMark(text: String): Boolean = text.trimStart('*', '`', '"', ' ').startsWith(PromptBuilder.OPERATE)

    private fun couldBecomeOperateMark(text: String): Boolean =
        PromptBuilder.OPERATE.startsWith(text.trimStart('*', '`', '"', ' '))

    // endregion

    // region 画面の操作

    private suspend fun operate(request: String, ask: Ask, shortcut: Shortcut?) {
        val target = device()
        if (target == null) {
            // 画面を操作できなくても、開くところまではできる
            val result = shortcut?.let { phone.open(it.first) }
            if (result?.success == true) add(ChatItem.Changed(newId(), result.message, true))
            add(ChatItem.Missing(newId(), Need.ACCESSIBILITY, Need.ACCESSIBILITY.reason, request, ask))
            return
        }
        val id = newId()
        add(ChatItem.Run(id, request, true, 0, "準備中", emptyList(), Outcome.NONE))
        val chosen = choice()
        val before = loop.state.value.logs.lastOrNull()?.id ?: -1L
        if (!loop.start(request, chosen.mode, chosen.path, target, shortcut)) {
            editRun(id) { it.copy(running = false, status = "ほかの操作が終わっていません", outcome = Outcome.FAILED) }
            return
        }
        try {
            loop.state.transformWhile {
                emit(it)
                it.running
            }.collect { s ->
                val steps = s.logs.filter { it.id > before }.mapNotNull { it.friendly }
                editRun(id) {
                    it.copy(running = s.running, step = s.step, status = s.status, steps = steps, outcome = s.outcome)
                }
            }
        } catch (e: CancellationException) {
            loop.stop("会話を止めました")
            throw e
        }
    }

    // endregion

    /** 終わったとき、途中のまま残った項目を片づける。保存し終えてから、次の頼みを受け付ける。 */
    private fun settle() {
        _state.update { s -> s.copy(items = s.items.mapNotNull(::finished).takeLast(MAX_ITEMS)) }
        store.save(_state.value.items)
        _state.update { it.copy(busy = false) }
    }

    private fun finished(item: ChatItem): ChatItem? = when (item) {
        is ChatItem.Answer -> item.copy(writing = false, status = "").takeIf { it.text.isNotBlank() }
        is ChatItem.Run ->
            if (item.running) item.copy(running = false, status = "停止しました", outcome = Outcome.STOPPED) else item
        else -> item
    }

    @Synchronized
    private fun newId(): Long = nextId++

    private fun add(item: ChatItem) = _state.update { it.copy(items = it.items + item) }

    private fun remove(id: Long) = _state.update { s -> s.copy(items = s.items.filter { it.id != id }) }

    private fun editAnswer(id: Long, change: (ChatItem.Answer) -> ChatItem.Answer) = edit(id) {
        if (it is ChatItem.Answer) change(it) else it
    }

    private fun editRun(id: Long, change: (ChatItem.Run) -> ChatItem.Run) = edit(id) {
        if (it is ChatItem.Run) change(it) else it
    }

    private fun edit(id: Long, change: (ChatItem) -> ChatItem) = _state.update { s ->
        s.copy(items = s.items.map { if (it.id == id) change(it) else it })
    }

    private companion object {
        const val CHAT_OUTPUT_TOKENS = 768
        const val MAX_TURNS = 24
        const val MAX_ITEMS = 200
    }
}

/** 会話を端末の中のファイルに残す。壊れていれば、空の会話から始める。 */
class ChatStore(private val file: File) {

    fun load(): List<ChatItem> = try {
        if (!file.exists()) emptyList() else parse(JSONArray(file.readText()))
    } catch (e: IOException) {
        emptyList()
    } catch (e: JSONException) {
        emptyList()
    }

    @Synchronized
    fun save(items: List<ChatItem>) {
        if (items.isEmpty()) {
            file.delete()
            return
        }
        val array = JSONArray()
        items.forEach { array.put(encode(it)) }
        try {
            val next = File(file.path + ".new")
            next.writeText(array.toString())
            next.renameTo(file)
        } catch (e: IOException) {
            // 空き容量がないときなど。会話は画面に残っているので、次の保存に任せる
        }
    }

    private fun encode(item: ChatItem): JSONObject {
        val o = JSONObject().put("id", item.id)
        return when (item) {
            is ChatItem.User -> o.put("k", "user").put("t", item.text)
            is ChatItem.Answer -> o.put("k", "answer").put("t", item.text).put("e", item.engine)
            is ChatItem.Changed -> o.put("k", "changed").put("t", item.text).put("ok", item.success)
            is ChatItem.Run -> o.put("k", "run").put("t", item.goal).put("n", item.step).put("s", item.status)
                .put("steps", JSONArray(item.steps)).put("o", item.outcome.name)
            is ChatItem.Missing -> o.put("k", "missing").put("t", item.request).put("need", item.need.name)
                .put("d", item.detail).put("ask", item.ask.name)
        }
    }

    private fun parse(array: JSONArray): List<ChatItem> = (0 until array.length()).mapNotNull { i ->
        val o = array.getJSONObject(i)
        val id = o.getLong("id")
        val text = o.optString("t")
        when (o.optString("k")) {
            "user" -> ChatItem.User(id, text)
            "answer" -> ChatItem.Answer(id, text, engine = o.optString("e"))
            "changed" -> ChatItem.Changed(id, text, o.optBoolean("ok"))
            "run" -> {
                val steps = o.optJSONArray("steps") ?: JSONArray()
                ChatItem.Run(
                    id = id,
                    goal = text,
                    running = false,
                    step = o.optInt("n"),
                    status = o.optString("s"),
                    steps = (0 until steps.length()).map(steps::getString),
                    outcome = Outcome.entries.firstOrNull { it.name == o.optString("o") } ?: Outcome.NONE,
                )
            }

            "missing" -> Need.entries.firstOrNull { it.name == o.optString("need") }?.let { need ->
                val ask = Ask.entries.firstOrNull { it.name == o.optString("ask") } ?: Ask.AUTO
                ChatItem.Missing(id, need, o.optString("d"), text, ask)
            }

            else -> null
        }
    }
}
