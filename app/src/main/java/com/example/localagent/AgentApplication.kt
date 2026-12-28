package com.example.localagent

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** ルーター、会話、自律ループをアプリ全体で1つだけ持つ。画面を閉じても続く。 */
class AgentApplication : Application() {

    lateinit var router: HybridLlmRouter
        private set
    lateinit var keys: KeyVault
        private set
    lateinit var online: OnlineEngine
        private set
    lateinit var phone: PhoneControl
        private set
    lateinit var chat: ChatManager
        internal set
    lateinit var loopManager: AgentLoopManager
        internal set

    private var startedActivities = 0

    /** AICoreは自分のアプリが最前面のときだけ使えるため、ルーターがこれを見て経路を決める。 */
    val isInForeground: Boolean get() = startedActivities > 0

    override fun onCreate() {
        super.onCreate()
        // QNNのライブラリが読み込まれる前に設定する必要があるので、いちばん最初に行う
        configureHexagonLibraryPath()
        registerActivityLifecycleCallbacks(ForegroundTracker())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        keys = KeyVault(this)
        val settings = AgentSettings(this)
        online = OnlineEngine(
            choice = {
                val provider = settings.provider
                keys.load(provider)?.let { OnlineChoice(provider, settings.onlineModel(provider), it) }
            },
            onKeyRejected = keys::markRejected,
        )
        router = HybridLlmRouter(this, online) { isInForeground }
        phone = PhoneControl(this) { AgentAccessibilityService.connected.value }
        loopManager = AgentLoopManager(llm = router, scope = scope)
        chat = createChat(router, loopManager)
    }

    /** テストでは、台本どおりに答えるLLMを渡して作り直す。 */
    internal fun createChat(llm: LlmGateway, loop: AgentLoopManager): ChatManager {
        val settings = AgentSettings(this)
        return ChatManager(
            llm = llm,
            loop = loop,
            phone = phone,
            device = { AgentAccessibilityService.connected.value },
            choice = {
                ModelChoice(
                    mode = settings.mode,
                    path = settings.modelPath?.takeIf { File(it).isFile },
                    available = ModelCatalog.find(this).isNotEmpty(),
                )
            },
            store = ChatStore(File(filesDir, "chat.json")),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }

    /** Hexagon DSP側のローダーに、V79用のスケルトンライブラリの置き場所を教える。区切りはセミコロン。 */
    private fun configureHexagonLibraryPath() {
        val path = listOf(
            applicationInfo.nativeLibraryDir,
            "/vendor/lib64/rfs/dsp/snap",
            "/vendor/lib/rfsa/adsp",
            "/vendor/dsp/cdsp",
            "/vendor/dsp",
        ).joinToString(";")
        try {
            Os.setenv("ADSP_LIBRARY_PATH", path, true)
        } catch (e: ErrnoException) {
            Log.w("LocalAgent", "ADSP_LIBRARY_PATH を設定できませんでした", e)
        }
    }

    private inner class ForegroundTracker : ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            startedActivities++
        }

        override fun onActivityStopped(activity: Activity) {
            startedActivities--
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
