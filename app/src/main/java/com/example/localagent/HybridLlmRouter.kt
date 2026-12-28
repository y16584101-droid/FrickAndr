package com.example.localagent

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** 画面で選ぶ使用モデル。端末の中の3つは、使えないときに互いに切り替わる。オンラインとの間では、どちらの向きにも切り替えない。 */
enum class ModelMode(val label: String) {
    AUTO("自動"),
    AICORE("AICore"),
    LITERT_NPU("LiteRT-LM NPU"),
    ONLINE("オンライン"),
}

/** 推論の種類。経路はこれとモードで決まる。 */
enum class TaskKind {
    /** 会話の返事。書けたところから順に見せる。 */
    CHAT,

    /** 実行前の短い計画。自分のアプリが前にあるうちに行う。 */
    PLAN,

    /** 要素が少なく、直前の操作も成功している画面での次の1手。 */
    LIGHT,

    /** 要素が多い画面や、失敗からの立て直し。 */
    HEAVY,
}

class LlmRequest(
    val kind: TaskKind,
    val mode: ModelMode,
    val modelPath: String?,
    val system: String,
    val maxOutputTokens: Int,
    /** 使うモデルの文脈長に合わせた予算（トークン数）を受け取り、本文を作る。 */
    val buildPrompt: (budget: Int) -> String,
    /** 会話のとき、ここまでに書けた全文を受け取る。false を返すと、そこで生成を打ち切る。 */
    val onPartial: ((text: String) -> Boolean)? = null,
    /** 会話のやりとり。オンラインAIには、つないだ本文の代わりにこれを順番のまま渡す。 */
    val turns: List<ChatTurn> = emptyList(),
    /** [turns] と一緒に渡す、時刻などの端末の情報。 */
    val facts: String = "",
)

data class LlmReply(val text: String, val engine: String, val elapsedMs: Long)

open class LlmUnavailableException(message: String) : Exception(message)

/** 自律ループから見たLLM。テストでは差し替える。 */
interface LlmGateway {
    /** 使うモデルを読み込んでおく。使えるエンジンの説明を返し、1つもなければ [LlmUnavailableException]。 */
    suspend fun prepare(mode: ModelMode, modelPath: String?, log: (String) -> Unit): String

    /** 新しい実行のたびに呼び、前回の「AICoreは使えない」という記録を消す。 */
    fun beginRun()

    suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply

    /** ほかのアプリが前に出ていても使えるモデル（LiteRT-LMかオンライン）があるか。 */
    suspend fun worksInBackground(mode: ModelMode): Boolean

    /** 読み込んだモデルと、変換の途中結果を捨てる。次の実行で読み込み直す。 */
    suspend fun release()
}

/**
 * AICore（Gemini Nano）と LiteRT-LM（Hexagon NPU）を使い分ける2段階ルーター。
 * 本人が「オンライン」を選んだときだけ、代わりに [OnlineEngine] を使う。
 *
 * | モード        | PLAN / LIGHT       | HEAVY / CHAT       |
 * |---------------|--------------------|--------------------|
 * | AUTO          | AICore → LiteRT-LM | LiteRT-LM → AICore |
 * | AICORE        | AICore → LiteRT-LM | AICore → LiteRT-LM |
 * | LITERT_NPU    | LiteRT-LM → AICore | LiteRT-LM → AICore |
 * | ONLINE        | オンラインだけ     | オンラインだけ     |
 *
 * ML Kit GenAI は、呼び出したアプリが最前面にいるときだけ動く。ほかのアプリを操作している間は
 * BACKGROUND_USE_BLOCKED が返るので、その実行では以後 AICore を試さず LiteRT-LM だけで進める。
 */
class HybridLlmRouter(
    context: Context,
    private val online: OnlineEngine = OnlineEngine(choice = { null }),
    private val isAppInForeground: () -> Boolean,
) : LlmGateway {

    private enum class Route { AICORE, LITERT }

    private val aicore = AicoreEngine()
    private val liteRt = LiteRtLmEngine(context.applicationContext)

    @Volatile
    private var aicoreBlockedInBackground = false

    override fun beginRun() {
        aicoreBlockedInBackground = false
    }

    override suspend fun prepare(mode: ModelMode, modelPath: String?, log: (String) -> Unit): String {
        if (mode == ModelMode.ONLINE) return online.ensureReady()
        val ready = mutableListOf<String>()
        val problems = mutableListOf<String>()

        try {
            ready += liteRt.ensureLoaded(modelPath, log).description
        } catch (e: LlmUnavailableException) {
            problems += "LiteRT-LM: ${e.message}"
        }

        // LiteRT-LMだけの指定でも、それが使えないときはAICoreに頼る
        if (mode != ModelMode.LITERT_NPU || ready.isEmpty()) {
            try {
                aicore.ensureReady(log)
                ready += "AICore（Gemini Nano）"
            } catch (e: LlmUnavailableException) {
                problems += "AICore: ${e.message}"
            } catch (e: AicoreEngine.BackgroundBlockedException) {
                // 呼び出しパネルから始めたときは、すでにほかのアプリが前に出ている
                aicoreBlockedInBackground = true
                problems += "AICore: ほかのアプリが前に出ている間は使えません"
            }
        }

        problems.forEach(log)
        if (ready.isEmpty()) throw LlmUnavailableException(problems.joinToString(" / "))
        return ready.joinToString(" + ")
    }

    override suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply {
        if (request.mode == ModelMode.ONLINE) return online.generate(request, log)
        val problems = mutableListOf<String>()
        for (route in routesFor(request)) {
            try {
                return when (route) {
                    Route.AICORE -> generateWithAicore(request, log)
                    Route.LITERT -> liteRt.generate(request, log)
                }
            } catch (e: LlmUnavailableException) {
                problems += "$route: ${e.message}"
                log("$route は使えません（${e.message}）。もう一方を試します")
            }
        }
        throw LlmUnavailableException(
            problems.ifEmpty { listOf("使えるモデルがありません") }.joinToString(" / "),
        )
    }

    override suspend fun worksInBackground(mode: ModelMode): Boolean = mode == ModelMode.ONLINE || liteRt.hasModel()

    override suspend fun release() {
        aicoreBlockedInBackground = false
        liteRt.release()
    }

    private fun routesFor(request: LlmRequest): List<Route> {
        val ordered = when (request.mode) {
            ModelMode.AICORE -> listOf(Route.AICORE, Route.LITERT)
            ModelMode.LITERT_NPU -> listOf(Route.LITERT, Route.AICORE)
            ModelMode.AUTO, ModelMode.ONLINE -> when (request.kind) {
                TaskKind.PLAN, TaskKind.LIGHT -> listOf(Route.AICORE, Route.LITERT)
                TaskKind.HEAVY, TaskKind.CHAT -> listOf(Route.LITERT, Route.AICORE)
            }
        }
        val skipAicore = aicoreBlockedInBackground && !isAppInForeground()
        return if (skipAicore) ordered.filter { it != Route.AICORE } else ordered
    }

    private suspend fun generateWithAicore(request: LlmRequest, log: (String) -> Unit): LlmReply = try {
        aicore.generate(request, log)
    } catch (e: AicoreEngine.BackgroundBlockedException) {
        aicoreBlockedInBackground = true
        log("AICoreは、ほかのアプリが前に出ている間は使えません。ここからはLiteRT-LMで進めます")
        throw LlmUnavailableException("最前面でないため拒否されました")
    }
}

/** システム標準のAICore（Gemini Nano）を ML Kit GenAI Prompt API で呼ぶ。 */
private class AicoreEngine {

    class BackgroundBlockedException : Exception()

    private val model: GenerativeModel by lazy { Generation.getClient() }

    /** 電池の割り当てを使い切ったとき、この時刻（elapsedRealtime）までは呼ばない。 */
    private var pausedUntil = 0L

    private var ready = false

    suspend fun ensureReady(log: (String) -> Unit) {
        val status = guard { model.checkStatus() }
        when (status) {
            FeatureStatus.AVAILABLE -> Unit
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> download(log)
            else -> throw LlmUnavailableException("この端末の状態ではGemini Nanoを使えません")
        }
        guard { model.warmup() }
        ready = true
    }

    private suspend fun download(log: (String) -> Unit) {
        log("Gemini Nanoをシステムが準備しています（Wi-Fiが必要なことがあります）")
        var failure: GenAiException? = null
        guard {
            model.download().collect { status ->
                when (status) {
                    is DownloadStatus.DownloadStarted -> log("Gemini Nanoのダウンロードを始めました")
                    is DownloadStatus.DownloadCompleted -> log("Gemini Nanoの準備ができました")
                    is DownloadStatus.DownloadFailed -> failure = status.e
                    is DownloadStatus.DownloadProgress -> Unit
                }
            }
        }
        failure?.let { throw LlmUnavailableException("ダウンロードに失敗しました（コード ${it.errorCode}）") }
    }

    suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply {
        val waitMs = pausedUntil - SystemClock.elapsedRealtime()
        if (waitMs > 0) throw LlmUnavailableException("電池の割り当て待ち（あと約${waitMs / 60_000 + 1}分）")

        if (!ready) ensureReady(log)

        val limit = guard { model.getTokenLimit() }
        val budget = limit - request.maxOutputTokens - TokenEstimator.estimate(request.system) - SAFETY_MARGIN
        val prompt = request.system + "\n\n" + request.buildPrompt(budget.coerceIn(MIN_BUDGET, MAX_BUDGET))
        val started = SystemClock.elapsedRealtime()

        var backoffMs = 1_000L
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                val chat = request.kind == TaskKind.CHAT
                val content = generateContentRequest(TextPart(prompt)) {
                    temperature = if (chat) 0.7f else 0.2f
                    topK = if (chat) 40 else 10
                    candidateCount = 1
                    maxOutputTokens = request.maxOutputTokens
                }
                val onPartial = request.onPartial
                val text = if (onPartial == null) {
                    model.generateContent(content).candidates.firstOrNull()?.text.orEmpty()
                } else {
                    // 届くのは書き足された分だけなので、つないで全文にする
                    val written = StringBuilder()
                    model.generateContentStream(content).takeWhile { chunk ->
                        written.append(chunk.candidates.firstOrNull()?.text.orEmpty())
                        onPartial(written.toString())
                    }.collect()
                    written.toString()
                }
                if (text.isBlank()) throw LlmUnavailableException("返答が空でした")
                return LlmReply(text, "AICore", SystemClock.elapsedRealtime() - started)
            } catch (e: GenAiException) {
                val retryMs = e.retryDelay.toMillis()
                when (e.errorCode) {
                    GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> throw BackgroundBlockedException()

                    GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> {
                        pausedUntil = SystemClock.elapsedRealtime() + if (retryMs > 0) retryMs else ONE_HOUR_MS
                        throw LlmUnavailableException("電池の割り当てを使い切りました")
                    }

                    GenAiException.ErrorCode.BUSY -> {
                        val pause = if (retryMs > 0) retryMs else backoffMs
                        if (attempt == MAX_ATTEMPTS - 1 || pause > MAX_BUSY_WAIT_MS) {
                            throw LlmUnavailableException("AICoreが混み合っています")
                        }
                        delay(pause)
                        backoffMs *= 2
                    }

                    else -> throw LlmUnavailableException(describe(e))
                }
            }
        }
        throw LlmUnavailableException("AICoreが混み合っています")
    }

    private suspend fun <T> guard(block: suspend () -> T): T = try {
        block()
    } catch (e: GenAiException) {
        if (e.errorCode == GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED) throw BackgroundBlockedException()
        throw LlmUnavailableException(describe(e))
    }

    private fun describe(e: GenAiException): String = when (e.errorCode) {
        GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE -> "システムの更新が必要です"
        GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> "空き容量が足りません"
        GenAiException.ErrorCode.AICORE_INCOMPATIBLE -> "AICoreの更新が必要です"
        GenAiException.ErrorCode.REQUEST_TOO_LARGE -> "入力が長すぎます"
        else -> "エラー ${e.errorCode}: ${e.message}"
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val MAX_BUSY_WAIT_MS = 8_000L
        const val ONE_HOUR_MS = 3_600_000L
        const val SAFETY_MARGIN = 64
        const val MIN_BUDGET = 200
        const val MAX_BUDGET = 2_400
    }
}

/** 端末に置かれた .litertlm ファイル。 */
data class ModelFile(val path: String, val name: String, val sizeBytes: Long) {
    /** ファイル名に入っているSoCの型番（例: sm8750）。汎用モデルなら null。 */
    val soc: String? get() = SOC_PATTERN.find(name.lowercase())?.value
    val isForThisPhone: Boolean get() = soc == TARGET_SOC
    val isGeneric: Boolean get() = soc == null && "npu" !in name.lowercase()

    companion object {
        /** Snapdragon 8 Elite の型番。 */
        const val TARGET_SOC = "sm8750"
        private val SOC_PATTERN = Regex("sm\\d{4}")
    }
}

/** モデルの置き場所を探す。SM8750用、汎用、その他の順に並べる。 */
object ModelCatalog {
    fun find(context: Context): List<ModelFile> {
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val roots = listOfNotNull(downloads, context.getExternalFilesDir("models"))
        return roots.flatMap { root ->
            root.walkTopDown().maxDepth(3)
                .filter { it.isFile && it.extension.equals("litertlm", ignoreCase = true) && it.canRead() }
                .toList()
        }
            .distinctBy { it.absolutePath }
            .map { ModelFile(it.absolutePath, it.name, it.length()) }
            .sortedWith(
                compareBy<ModelFile> { if (it.isForThisPhone) 0 else if (it.isGeneric) 1 else 2 }
                    .thenByDescending { it.sizeBytes },
            )
    }
}

/** LiteRT-LM。SM8750向けモデルはHexagon NPU（QNN）、汎用モデルはGPU、CPUの順で動かす。 */
private class LiteRtLmEngine(private val context: Context) {

    class Loaded(
        val engine: Engine,
        val path: String,
        val backendName: String,
        val isNpu: Boolean,
        val contextTokens: Int,
    ) {
        val description: String get() = "LiteRT-LM $backendName（${File(path).name}、文脈$contextTokens）"
    }

    /** ネイティブの初期化と推論を1本のスレッドに集め、同時に2つ走らないようにする。 */
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "litertlm") }.asCoroutineDispatcher()
    private val mutex = Mutex()
    private var loaded: Loaded? = null
    private var requestedPath: String? = null

    /** 同じプロセスで一度NPUを閉じると、開き直しに失敗することがある。案内文を変えるために覚えておく。 */
    private var npuWasClosed = false

    suspend fun ensureLoaded(modelPath: String?, log: (String) -> Unit): Loaded = mutex.withLock {
        loadLocked(modelPath, log)
    }

    suspend fun hasModel(): Boolean = withContext(Dispatchers.IO) { ModelCatalog.find(context).isNotEmpty() }

    private suspend fun loadLocked(modelPath: String?, log: (String) -> Unit): Loaded {
        loaded?.let { if (requestedPath == modelPath) return it }
        val all = withContext(dispatcher) { ModelCatalog.find(context) }
        val chosen = if (modelPath != null) all.firstOrNull { it.path == modelPath } else all.firstOrNull()
        val candidates = (listOfNotNull(chosen) + all.filter { it.isGeneric }).distinctBy { it.path }
        if (candidates.isEmpty()) {
            throw LlmUnavailableException("Downloadフォルダに .litertlm モデルが見つかりません")
        }
        return withContext(dispatcher) {
            closeCurrent()
            val problems = mutableListOf<String>()
            for (file in candidates) {
                val details = inspect(file)
                for (backend in details.backends) {
                    log("${file.name} を${backend.label}で読み込んでいます")
                    try {
                        val result = open(file, backend, details.contextTokens)
                        loaded = result
                        requestedPath = modelPath
                        return@withContext result
                    } catch (e: Exception) {
                        problems += "${file.name}（${backend.label}）: ${shortMessage(e, backend)}"
                    } catch (e: UnsatisfiedLinkError) {
                        problems += "${file.name}（${backend.label}）: 必要なライブラリがありません"
                    }
                }
            }
            throw LlmUnavailableException(problems.joinToString(" / "))
        }
    }

    private enum class Target(val label: String) { NPU("Hexagon NPU"), GPU("GPU"), CPU("CPU") }

    private class ModelDetails(val backends: List<Target>, val contextTokens: Int)

    /** モデル自身の情報から、使えるバックエンドと文脈長を調べる。読めなければファイル名で判断する。 */
    private fun inspect(file: ModelFile): ModelDetails {
        var declared: List<BackendType> = emptyList()
        var declaredContext = 0
        try {
            ModelInfo.from(file.path).use { info ->
                declared = info.supportedBackends(Modality.TEXT)
                declaredContext = info.maxContextTokens()
            }
        } catch (e: Exception) {
            Log.w(TAG, "モデル情報を読めませんでした: ${file.name}", e)
        }
        val useNpu = BackendType.NPU in declared || !file.isGeneric
        val fromName = Regex("ekv(\\d+)").find(file.name)?.groupValues?.get(1)?.toIntOrNull()
        val contextTokens = when {
            fromName != null -> fromName
            declaredContext > 0 -> declaredContext
            useNpu -> 1_280
            else -> 4_096
        }
        // NPU用に変換済みのモデルはGPUやCPUでは動かない
        val backends = if (useNpu) listOf(Target.NPU) else listOf(Target.GPU, Target.CPU)
        return ModelDetails(backends, contextTokens.coerceAtMost(MAX_CONTEXT))
    }

    private fun open(file: ModelFile, target: Target, contextTokens: Int): Loaded {
        val backend = when (target) {
            Target.NPU -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
            Target.GPU -> Backend.GPU()
            Target.CPU -> Backend.CPU()
        }
        val cache = File(context.cacheDir, "litertlm").apply { mkdirs() }
        val engine = Engine(
            EngineConfig(
                modelPath = file.path,
                backend = backend,
                // NPU用モデルの文脈長は変換時に固定されているので、指定しない
                maxNumTokens = if (target == Target.NPU) null else contextTokens,
                cacheDir = cache.absolutePath,
            ),
        )
        try {
            engine.initialize()
        } catch (e: Exception) {
            if (engine.isInitialized()) engine.close()
            throw e
        }
        return Loaded(engine, file.path, target.label, target == Target.NPU, contextTokens)
    }

    suspend fun release() = mutex.withLock {
        withContext(dispatcher) {
            closeCurrent()
            File(context.cacheDir, "litertlm").deleteRecursively()
            Unit
        }
    }

    private fun closeCurrent() {
        val current = loaded ?: return
        loaded = null
        requestedPath = null
        if (current.isNpu) npuWasClosed = true
        current.engine.close()
    }

    private fun shortMessage(e: Exception, target: Target): String {
        val detail = (e.message ?: e.javaClass.simpleName).lineSequence().first().take(160)
        return if (target == Target.NPU && npuWasClosed) {
            "$detail（モデルを切り替えた後は、アプリを完全に終了して開き直してください）"
        } else {
            detail
        }
    }

    suspend fun generate(request: LlmRequest, log: (String) -> Unit): LlmReply = mutex.withLock {
        val current = loadLocked(request.modelPath, log)
        val budget = current.contextTokens - request.maxOutputTokens -
            TokenEstimator.estimate(request.system) - SAFETY_MARGIN
        val prompt = request.buildPrompt(budget.coerceIn(MIN_BUDGET, MAX_BUDGET))
        val started = SystemClock.elapsedRealtime()
        val text = try {
            withContext(dispatcher) {
                // 文脈を使い切らないよう、1手ごとに新しい会話で始める
                val conversation = current.engine.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(request.system),
                        // NPUはサンプラーの指定を受け付けないため、モデルの既定値を使う
                        samplerConfig = when {
                            current.isNpu -> null
                            request.kind == TaskKind.CHAT -> SamplerConfig(topK = 40, topP = 0.95, temperature = 0.7)
                            else -> SamplerConfig(topK = 10, topP = 0.9, temperature = 0.2)
                        },
                        maxOutputToken = request.maxOutputTokens,
                    ),
                )
                runConversation(conversation, prompt, request.onPartial)
            }
        } catch (e: TimeoutCancellationException) {
            throw LlmUnavailableException("${(if (request.onPartial == null) INFERENCE_TIMEOUT_MS else CHAT_TIMEOUT_MS) / 1000}秒以内に返答がありませんでした")
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmUnavailableException) {
            throw e
        } catch (e: Exception) {
            throw LlmUnavailableException((e.message ?: e.javaClass.simpleName).take(160))
        }
        if (text.isBlank()) throw LlmUnavailableException("返答が空でした")
        LlmReply(text, "LiteRT-LM ${current.backendName}", SystemClock.elapsedRealtime() - started)
    }

    /** JSONが1つそろった時点（会話なら [onPartial] が false を返した時点）で生成を打ち切る。停止ボタンで取り消されたときもネイティブ側を止めてから閉じる。 */
    private suspend fun runConversation(
        conversation: Conversation,
        prompt: String,
        onPartial: ((String) -> Boolean)?,
    ): String {
        val output = StringBuffer()
        val enough = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        var submitted = false
        try {
            withTimeout(if (onPartial == null) INFERENCE_TIMEOUT_MS else CHAT_TIMEOUT_MS) {
                conversation.sendMessageStream(
                    prompt,
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            output.append(message.toString())
                            val text = output.toString()
                            val stop = if (onPartial == null) {
                                ActionParser.firstJsonObject(text) != null
                            } else {
                                !enough.isCompleted && !onPartial(text)
                            }
                            if (stop) enough.complete(Unit)
                        }

                        override fun onDone() {
                            finished.complete(Unit)
                            enough.complete(Unit)
                        }

                        override fun onError(throwable: Throwable) {
                            finished.complete(Unit)
                            enough.completeExceptionally(
                                LlmUnavailableException((throwable.message ?: "推論エラー").take(160)),
                            )
                        }
                    },
                )
                submitted = true
                enough.await()
            }
            return output.toString()
        } finally {
            withContext(NonCancellable) {
                if (submitted && !finished.isCompleted) {
                    conversation.cancelProcess()
                    withTimeoutOrNull(CANCEL_WAIT_MS) { finished.await() }
                }
                conversation.close()
            }
        }
    }

    private companion object {
        const val TAG = "LocalAgent"
        const val MAX_CONTEXT = 4_096
        const val SAFETY_MARGIN = 64
        const val MIN_BUDGET = 200
        const val MAX_BUDGET = 2_400
        const val INFERENCE_TIMEOUT_MS = 90_000L
        const val CHAT_TIMEOUT_MS = 240_000L
        const val CANCEL_WAIT_MS = 5_000L
    }
}
