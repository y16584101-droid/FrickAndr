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

data class LogEntry(val id: Long, val timeMillis: Long, val step: Int, val kind: LogKind, val text: String)

data class AgentUiState(
    val running: Boolean = false,
    val step: Int = 0,
    val status: String = "待機中",
    val logs: List<LogEntry> = emptyList(),
)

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
    fun start(goal: String, mode: ModelMode, modelPath: String?, device: AgentDevice): Boolean {
        val trimmed = goal.trim()
        if (trimmed.isEmpty() || isRunning || job?.isActive == true) return false
        this.device = device
        _state.value = AgentUiState(running = true, status = "準備中")
        job = scope.launch {
            val outcome = try {
                run(trimmed, mode, modelPath, device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmUnavailableException) {
                log(0, LogKind.ERROR, "モデルを使えません: ${e.message}")
                "モデルを使えないため止まりました"
            } catch (e: Exception) {
                log(0, LogKind.ERROR, "予期しないエラー: ${e.message ?: e.javaClass.simpleName}")
                "エラーで止まりました"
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
        finish("停止しました")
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
    private fun finish(outcome: String) {
        if (!_state.value.running) return
        _state.update { it.copy(running = false, status = outcome) }
        device?.showFinished(outcome)
        device = null
    }

    private suspend fun run(goal: String, mode: ModelMode, modelPath: String?, device: AgentDevice): String {
        llm.beginRun()
        log(0, LogKind.INFO, "ゴール: $goal")
        report(device, 0, "モデルを準備しています")
        val engines = llm.prepare(mode, modelPath) { log(0, LogKind.INFO, it) }
        log(0, LogKind.INFO, "使用できるモデル: $engines")

        val allApps = device.launchableApps()
        val apps = Relevance.selectApps(goal, allApps, MAX_APPS_IN_PROMPT)
        val plan = makePlan(goal, mode, modelPath, apps, device)

        val history = mutableListOf<String>()
        var correction: String? = null
        var failuresInARow = 0
        var actionsPerformed = 0
        var previous: ScreenSnapshot? = null
        var lastAction: AgentAction? = null
        var ineffectiveRepeats = 0

        for (step in 1..MAX_STEPS) {
            _state.update { it.copy(step = step) }

            // ① 画面の取得
            report(device, step, "画面を読み取っています")
            val screen = captureSettled(device, previous?.signature())
                ?: return "画面を読み取れないため止まりました（画面ロック中の可能性があります）"

            // 直前の操作で画面が変わったかを履歴に書き足す
            val before = previous
            if (before != null && lastAction != null && history.isNotEmpty()) {
                val changed = before.signature() != screen.signature()
                history[history.lastIndex] += if (changed) " / screen changed" else " / NO EFFECT"
                ineffectiveRepeats = if (changed) 0 else ineffectiveRepeats + 1
                if (ineffectiveRepeats >= MAX_INEFFECTIVE) {
                    return "操作しても画面が変わらないため止まりました"
                }
            }
            previous = null

            // ② LLMへ送信
            report(device, step, "次の操作を考えています")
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
                    if (++failuresInARow >= MAX_FAILURES) return "正しい指示が続けて得られず止まりました"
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
                    if (++failuresInARow >= MAX_FAILURES) return "ゴールに進めないため止まりました: ${action.reason}"
                    continue
                }
                log(step, LogKind.RESULT, action.describe())
                return "完了: ${action.reason}"
            }

            val checked = when (val validation = ActionValidator.validate(action, screen, allApps)) {
                is Validation.Ok -> validation
                is Validation.Rejected -> {
                    log(step, LogKind.ERROR, "${action.describe()} → ${validation.message}")
                    history += "$step ${action.describe()} -> rejected"
                    lastAction = null
                    correction = validation.message
                    if (++failuresInARow >= MAX_FAILURES) return "実行できる指示が続けて得られず止まりました"
                    continue
                }
            }

            val riskyLabel = RiskGuard.confirmationLabel(checked.action, checked.target)
            if (riskyLabel != null) {
                report(device, step, "確認を待っています")
                log(step, LogKind.INFO, "「$riskyLabel」を押してよいか確認しています")
                if (!device.confirm("「$riskyLabel」を押します。よろしいですか？")) {
                    log(step, LogKind.RESULT, "「$riskyLabel」は押しませんでした")
                    return "確認で中止しました"
                }
            }

            // ③ 実行
            report(device, step, checked.action.describe())
            val name = checked.target?.let { " 「${it.label.take(24)}」" }.orEmpty()
            log(step, LogKind.ACTION, checked.action.describe() + name)
            val result = device.perform(checked.action, checked.target)
            log(step, if (result.success) LogKind.RESULT else LogKind.ERROR, result.message)
            history += "$step ${checked.action.describe()}$name -> ${if (result.success) "ok" else "failed"}"
            if (result.success) {
                actionsPerformed++
                failuresInARow = 0
                correction = null
            } else {
                correction = result.message
                if (++failuresInARow >= MAX_FAILURES) return "操作が続けて失敗したため止まりました"
            }
            previous = screen
            lastAction = checked.action

            // ④ 画面遷移を待つ
            delay(transitionDelayMs)
        }
        return "${MAX_STEPS}ステップで終わらなかったため止まりました"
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
    private fun log(step: Int, kind: LogKind, text: String) {
        val entry = LogEntry(nextLogId++, clock(), step, kind, text)
        _state.update { it.copy(logs = (it.logs + entry).takeLast(MAX_LOGS)) }
    }

    companion object {
        const val MAX_STEPS = 15
        private const val MAX_FAILURES = 4
        private const val MAX_INEFFECTIVE = 3
        private const val LIGHT_ELEMENT_LIMIT = 12
        private const val MAX_APPS_IN_PROMPT = 6
        private const val STEP_OUTPUT_TOKENS = 160
        private const val PLAN_OUTPUT_TOKENS = 160
        private const val MAX_LOGS = 400
        private const val CAPTURE_ATTEMPTS = 4
        private const val CAPTURE_RETRY_MS = 700L
        private const val SETTLE_ATTEMPTS = 6
        private const val SETTLE_INTERVAL_MS = 250L
    }
}
