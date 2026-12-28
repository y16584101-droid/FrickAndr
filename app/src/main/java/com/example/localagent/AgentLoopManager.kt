package com.example.localagent

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class LogKind(val label: String) {
    INFO("状態"),
    THOUGHT("思考"),
    ACTION("実行"),
    RESULT("結果"),
    ERROR("エラー"),
}

/** [friendly] は会話の画面に出す言い方。会話に出さない記録では null。 */
data class LogEntry(
    val id: Long,
    val timeMillis: Long,
    val step: Int,
    val kind: LogKind,
    val text: String,
    val friendly: String? = null,
)

data class AgentUiState(
    val running: Boolean = false,
    val step: Int = 0,
    val status: String = "待機中",
    val logs: List<LogEntry> = emptyList(),
    val outcome: Outcome = Outcome.NONE,
)

/** HANDED は、最後の一押しを本人に任せて終わったとき。 */
enum class Outcome { NONE, DONE, HANDED, STOPPED, FAILED }

/** ループの終わり方。 */
private data class Ending(val outcome: Outcome, val text: String)

data class ActionResult(val success: Boolean, val message: String)

/** 自律ループから見た端末。実体は [AgentAccessibilityService]、テストでは差し替える。 */
interface AgentDevice {
    /** 今の画面を読み取る。画面ロック中などで読めなければ null。 */
    suspend fun capture(): ScreenSnapshot?

    suspend fun perform(action: AgentAction, target: UiElement?): ActionResult

    suspend fun launchableApps(): List<AppEntry>

    fun showStatus(step: Int, maxSteps: Int, text: String)

    /** 取り消せない操作の前に、オーバーレイで本人に確認する。 */
    suspend fun confirm(message: String): Boolean

    /** 結果を短い時間だけ表示して、オーバーレイを消す。 */
    fun showFinished(text: String)
}

/**
 * ReActの自律ループ。
 * ①画面をJSONで取得 → ②ゴール・履歴・画面をLLMへ → ③返ったJSONを検証して実行 → ④1.5秒待機 → ⑤繰り返し
 */
class AgentLoopManager(
    private val llm: LlmGateway,
    private val scope: CoroutineScope,
    private val transitionDelayMs: Long = 1_500,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var device: AgentDevice? = null
    private var nextLogId = 0L

    val isRunning: Boolean get() = _state.value.running

    /** 実行を始める。すでに動いていれば何もせず false。 */
    @Synchronized
    fun start(
        goal: String,
        mode: ModelMode,
        modelPath: String?,
        device: AgentDevice,
        shortcut: Shortcut? = null,
    ): Boolean {
        val trimmed = goal.trim()
        if (trimmed.isEmpty() || isRunning || job?.isActive == true) return false
        this.device = device
        _state.update { AgentUiState(running = true, status = "準備中", logs = it.logs) }
        job = scope.launch {
            val outcome = try {
                run(trimmed, mode, modelPath, device, shortcut)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmUnavailableException) {
                log(0, LogKind.ERROR, "モデルを使えません: ${e.message}")
                Ending(Outcome.FAILED, if (mode == ModelMode.ONLINE) "止まりました: ${e.message}" else "モデルを使えないため止まりました")
            } catch (e: Exception) {
                log(0, LogKind.ERROR, "予期しないエラー: ${e.message ?: e.javaClass.simpleName}")
                Ending(Outcome.FAILED, "エラーで止まりました")
            }
            finish(outcome)
        }
        return true
    }

    /** 停止ボタン、音量ボタン、アプリ画面から呼ぶ。以後の操作は1つも実行されない。 */
    @Synchronized
    fun stop(reason: String) {
        if (!isRunning) return
        job?.cancel()
        log(_state.value.step, LogKind.INFO, "停止しました（$reason）")
        finish(Ending(Outcome.STOPPED, "停止しました"))
    }

    /** 実行を止め、ログと状態を最初に戻し、読み込んだモデルを手放す。 */
    suspend fun reset() {
        stop("初期化")
        llm.release()
        _state.update { if (it.running) it else AgentUiState() }
    }

    fun clearLogs() = _state.update { it.copy(logs = emptyList()) }

    /** ループの外で起きたことをログに残す。 */
    fun note(kind: LogKind, text: String) = log(_state.value.step, kind, text)

    @Synchronized
    private fun finish(ending: Ending) {
        if (!_state.value.running) return
        _state.update { it.copy(running = false, status = ending.text, outcome = ending.outcome) }
        device?.showFinished(ending.text)
        device = null
    }

    private fun failed(text: String) = Ending(Outcome.FAILED, text)

    private suspend fun run(
        goal: String,
        mode: ModelMode,
        modelPath: String?,
        device: AgentDevice,
        shortcut: Shortcut?,
    ): Ending {
        llm.beginRun()
        log(0, LogKind.INFO, "ゴール: $goal")
        var opened: String? = null
        if (shortcut != null) {
            // 行き先が決まっている頼みは、LLMを待たずに進める
            when (val end = takeShortcut(shortcut, device)) {
                is ShortcutEnd.Finished -> return end.ending
                is ShortcutEnd.Continue -> opened = end.history
            }
        }
        val online = mode == ModelMode.ONLINE
        report(device, 0, "モデルを準備しています")
        val engines = try {
            llm.prepare(mode, modelPath) { log(0, LogKind.INFO, it) }
        } catch (e: LlmUnavailableException) {
            if (opened == null) throw e
            log(0, LogKind.ERROR, "モデルを使えません: ${e.message}")
            return failed("画面は開きました。続きを自動で進めるには、設定でモデルを用意してください")
        }
        log(0, LogKind.INFO, "使用できるモデル: $engines")

        val allApps = device.launchableApps()
        val apps = Relevance.selectApps(goal, allApps, if (online) MAX_APPS_ONLINE else MAX_APPS_IN_PROMPT)
        val plan = makePlan(goal, mode, modelPath, apps, device)

        val history = listOfNotNull(opened).toMutableList()
        var correction: String? = null
        var failuresInARow = 0
        var actionsPerformed = history.size
        var previous: ScreenSnapshot? = null
        var lastAction: AgentAction? = null
        var ineffectiveRepeats = 0

        for (step in 1..MAX_STEPS) {
            _state.update { it.copy(step = step) }

            // ① 画面の取得
            report(device, step, "画面を読み取っています")
            val screen = captureSettled(device, previous?.signature())
                ?: return failed("画面を読み取れないため止まりました（画面ロック中の可能性があります）")

            // 直前の操作で画面が変わったかを履歴に書き足す
            val before = previous
            if (before != null && lastAction != null && history.isNotEmpty()) {
                val changed = before.signature() != screen.signature()
                history[history.lastIndex] += if (changed) " / screen changed" else " / NO EFFECT"
                ineffectiveRepeats = if (changed) 0 else ineffectiveRepeats + 1
                if (ineffectiveRepeats >= MAX_INEFFECTIVE) {
                    return failed("操作しても画面が変わらないため止まりました")
                }
            }
            previous = null

            // ② LLMへ送信
            report(device, step, if (online) "オンラインAIが次の操作を考えています" else "次の操作を考えています")
            val simple = screen.elements.size <= LIGHT_ELEMENT_LIMIT && failuresInARow == 0 && ineffectiveRepeats == 0
            val note = correction
            val reply = llm.generate(
                LlmRequest(
                    kind = if (simple) TaskKind.LIGHT else TaskKind.HEAVY,
                    mode = mode,
                    modelPath = modelPath,
                    system = PromptBuilder.STEP_SYSTEM,
                    maxOutputTokens = STEP_OUTPUT_TOKENS,
                    buildPrompt = { budget ->
                        PromptBuilder.step(goal, plan, apps, history, step, MAX_STEPS, screen, note, budget)
                    },
                ),
            ) { log(step, LogKind.INFO, it) }
            log(step, LogKind.INFO, "${reply.engine}（${reply.elapsedMs / 100 / 10.0}秒、要素${screen.elements.size}個）")

            // ③ 検証
            val parsed = when (val result = ActionParser.parse(reply.text)) {
                is ParseResult.Success -> result
                is ParseResult.Failure -> {
                    log(step, LogKind.ERROR, result.message)
                    correction = result.message
                    if (++failuresInARow >= MAX_FAILURES) return failed("正しい指示が続けて得られず止まりました")
                    continue
                }
            }
            if (parsed.thought.isNotEmpty()) log(step, LogKind.THOUGHT, parsed.thought)

            val action = parsed.action
            if (action is AgentAction.Done) {
                if (actionsPerformed == 0) {
                    // 小さいモデルは、何もしないうちに終わったと答えることがある
                    correction = "No action was performed yet. Choose the first action."
                    log(step, LogKind.ERROR, "まだ何も操作していないため、完了の申告を受け付けませんでした")
                    if (++failuresInARow >= MAX_FAILURES) return failed("ゴールに進めないため止まりました: ${action.reason}")
                    continue
                }
                log(step, LogKind.RESULT, action.describe())
                return Ending(Outcome.DONE, action.reason)
            }

            val checked = when (val validation = ActionValidator.validate(action, screen, allApps)) {
                is Validation.Ok -> validation
                is Validation.Rejected -> {
                    log(step, LogKind.ERROR, "${action.describe()} → ${validation.message}")
                    history += "$step ${action.describe()} -> rejected"
                    lastAction = null
                    correction = validation.message
                    if (++failuresInARow >= MAX_FAILURES) return failed("実行できる指示が続けて得られず止まりました")
                    continue
                }
            }

            val question = RiskGuard.confirmationMessage(checked.action, checked.target, allApps)
            if (question != null) {
                report(device, step, "確認を待っています")
                log(step, LogKind.INFO, "確認: $question")
                if (!device.confirm(question)) {
                    log(step, LogKind.RESULT, "確認で「やめる」が選ばれました")
                    return Ending(Outcome.STOPPED, "確認で中止しました")
                }
            }

            // ③ 実行
            val friendly = checked.action.friendly(checked.target, allApps)
            report(device, step, friendly)
            val name = checked.target?.let { " 「${it.label.take(24)}」" }.orEmpty()
            log(step, LogKind.ACTION, checked.action.describe() + name, friendly)
            val result = device.perform(checked.action, checked.target)
            log(step, if (result.success) LogKind.RESULT else LogKind.ERROR, result.message)
            history += "$step ${checked.action.describe()}$name -> ${if (result.success) "ok" else "failed"}"
            if (result.success) {
                actionsPerformed++
                failuresInARow = 0
                correction = null
            } else {
                correction = result.message
                if (++failuresInARow >= MAX_FAILURES) return failed("操作が続けて失敗したため止まりました")
            }
            previous = screen
            lastAction = checked.action

            // ④ 画面遷移を待つ
            delay(transitionDelayMs)
        }
        return failed("${MAX_STEPS}ステップで終わらなかったため止まりました")
    }

    private sealed interface ShortcutEnd {
        data class Finished(val ending: Ending) : ShortcutEnd

        /** 続きはLLMで進める。[history] はここまでにした操作。 */
        data class Continue(val history: String) : ShortcutEnd
    }

    /** 決まった画面を開き、スイッチ1つで済む頼みならその場で終える。 */
    private suspend fun takeShortcut(shortcut: Shortcut, device: AgentDevice): ShortcutEnd {
        val before = device.capture()?.signature()
        val friendly = shortcut.first.friendly(null)
        report(device, 0, friendly)
        log(0, LogKind.ACTION, shortcut.first.describe(), friendly)
        val opened = device.perform(shortcut.first, null)
        log(0, if (opened.success) LogKind.RESULT else LogKind.ERROR, opened.message)
        if (!opened.success) return ShortcutEnd.Finished(failed(opened.message))
        val history = "0 ${shortcut.first.describe()} -> ok"
        delay(transitionDelayMs)

        val wanted = shortcut.switchTo ?: return ShortcutEnd.Continue(history)
        val page = shortcut.page ?: return ShortcutEnd.Continue(history)
        val word = if (wanted) "オン" else "オフ"
        var screen = captureSettled(device, before) ?: return ShortcutEnd.Continue(history)
        var found = mainSwitch(screen, page)
        for (attempt in 1..SWITCH_CHECKS) {
            // 電波を探すページは、枠だけ先に出てスイッチがあとから並ぶことがある
            if (found != null) break
            delay(SETTLE_INTERVAL_MS * 2)
            screen = captureWithRetry(device) ?: screen
            found = mainSwitch(screen, page)
        }
        val toggle = found
        if (toggle == null) {
            log(0, LogKind.INFO, "スイッチを見つけられませんでした: " + screen.elements.joinToString { it.label }.take(300))
            // Androidは、守りたいスイッチを自動操作のアプリには見せない。見えないまま当てずっぽうで押さず、本人に任せる
            return ShortcutEnd.Finished(
                Ending(Outcome.HANDED, "${page.label}は、このページで切り替えてください"),
            )
        }
        if (toggle.checked == wanted) {
            return ShortcutEnd.Finished(Ending(Outcome.DONE, "${page.label}はもう${word}になっています"))
        }
        val tap = AgentAction.Tap(toggle.centerX, toggle.centerY)
        val pressing = "${page.label}のスイッチを${word}にする"
        report(device, 0, pressing)
        log(0, LogKind.ACTION, tap.describe(), pressing)
        val pressed = device.perform(tap, toggle)
        log(0, if (pressed.success) LogKind.RESULT else LogKind.ERROR, pressed.message)
        delay(transitionDelayMs)
        repeat(SWITCH_CHECKS) {
            val now = captureWithRetry(device)?.let { mainSwitch(it, page) }?.checked
            if (now == wanted) return ShortcutEnd.Finished(Ending(Outcome.DONE, "${page.label}を${word}にしました"))
            delay(SETTLE_INTERVAL_MS * 2)
        }
        return ShortcutEnd.Continue("$history\n0 ${tap.describe()} -> ok / switch not changed yet")
    }

    /**
     * ページの主役のスイッチ。名前は、スイッチ自身か、それを囲む行から取る。
     * 名前が合わないときは、「オン」「使用中」とだけ書かれた一番上の帯か、1つしかない無名のものに限る。
     * 主役がAndroidに隠されていて、別のスイッチだけが見えていることがあるため。
     */
    private fun mainSwitch(screen: ScreenSnapshot, page: SettingsPage): UiElement? {
        val switches = screen.elements.filter { it.checked != null }.sortedBy { it.top }
        val names = switches.associateWith { switchName(it, screen) }
        return switches.firstOrNull { s -> page.words.any { it in names.getValue(s) } }
            ?: switches.firstOrNull()?.takeIf {
                page != SettingsPage.AIRPLANE &&
                    (names.getValue(it) in ON_OFF_LABELS || (names.getValue(it).isEmpty() && switches.size == 1))
            }
    }

    private fun switchName(switch: UiElement, screen: ScreenSnapshot): String {
        val row = screen.elements.filter {
            it !== switch && it.text.ifBlank { it.description }.isNotBlank() && it.left <= switch.left && it.right >= switch.right &&
                it.top <= switch.top && it.bottom >= switch.bottom
        }.minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
        return listOf(switch.text, switch.description, row?.text.orEmpty(), row?.description.orEmpty()).joinToString(" ").trim().lowercase()
    }

    /** 計画は助けになる情報でしかないので、失敗しても計画なしで進む。 */
    private suspend fun makePlan(
        goal: String,
        mode: ModelMode,
        modelPath: String?,
        apps: List<AppEntry>,
        device: AgentDevice,
    ): List<String> {
        report(device, 0, "手順を考えています")
        return try {
            val reply = llm.generate(
                LlmRequest(
                    kind = TaskKind.PLAN,
                    mode = mode,
                    modelPath = modelPath,
                    system = PromptBuilder.PLAN_SYSTEM,
                    maxOutputTokens = PLAN_OUTPUT_TOKENS,
                    buildPrompt = { budget -> PromptBuilder.plan(goal, apps, budget) },
                ),
            ) { log(0, LogKind.INFO, it) }
            val plan = PromptBuilder.parsePlan(reply.text)
            log(
                0,
                LogKind.THOUGHT,
                if (plan.isEmpty()) "計画なしで進めます" else "計画（${reply.engine}）: ${plan.joinToString(" → ")}",
            )
            plan
        } catch (e: LlmUnavailableException) {
            log(0, LogKind.ERROR, "計画を作れませんでした: ${e.message}")
            emptyList()
        }
    }

    /** 切り替わりの途中の画面で判断しないよう、続けて2回同じになるまで読み直す（上限あり）。 */
    private suspend fun captureSettled(device: AgentDevice, before: Int?): ScreenSnapshot? {
        var screen = captureWithRetry(device) ?: return null
        repeat(SETTLE_ATTEMPTS) {
            delay(SETTLE_INTERVAL_MS)
            val next = captureWithRetry(device) ?: return null
            // 操作前と同じ画面なら、まだ切り替わる前かもしれないので上限まで待つ
            if (next.signature() == screen.signature() && next.signature() != before) return next
            screen = next
        }
        return screen
    }

    private suspend fun captureWithRetry(device: AgentDevice): ScreenSnapshot? {
        repeat(CAPTURE_ATTEMPTS) { attempt ->
            device.capture()?.let { return it }
            if (attempt < CAPTURE_ATTEMPTS - 1) delay(CAPTURE_RETRY_MS)
        }
        return null
    }

    private fun report(device: AgentDevice, step: Int, text: String) {
        _state.update { if (it.running) it.copy(status = text) else it }
        if (isRunning) device.showStatus(step, MAX_STEPS, text)
    }

    @Synchronized
    private fun log(step: Int, kind: LogKind, text: String, friendly: String? = null) {
        val entry = LogEntry(nextLogId++, clock(), step, kind, text, friendly)
        _state.update { it.copy(logs = (it.logs + entry).takeLast(MAX_LOGS)) }
    }

    companion object {
        const val MAX_STEPS = 15
        private const val MAX_FAILURES = 4
        private const val MAX_INEFFECTIVE = 3
        private const val LIGHT_ELEMENT_LIMIT = 12
        private const val MAX_APPS_IN_PROMPT = 6
        private const val MAX_APPS_ONLINE = 20
        private const val STEP_OUTPUT_TOKENS = 160
        private const val PLAN_OUTPUT_TOKENS = 160
        private const val MAX_LOGS = 400
        private const val CAPTURE_ATTEMPTS = 4
        private const val CAPTURE_RETRY_MS = 700L
        private const val SETTLE_ATTEMPTS = 6
        private const val SETTLE_INTERVAL_MS = 250L
        private const val SWITCH_CHECKS = 6
        private val ON_OFF_LABELS = setOf("オン", "オフ", "使用中", "使用しない", "使用していません", "on", "off")
    }
}
