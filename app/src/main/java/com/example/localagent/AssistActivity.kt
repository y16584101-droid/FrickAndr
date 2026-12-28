package com.example.localagent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 「デフォルトのデジタル アシスタント アプリ」としての入り口。自分では何も表示しない。
 * 今のアプリを切り替えずに済むよう、入力欄はユーザー補助サービスのウィンドウ [AssistPanel] として出す。
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        val service = AgentAccessibilityService.connected.value
        when {
            service != null -> service.openAssistPanel()
            // アプリが立ち上がった直後は、オンでもつながるまで少しかかる
            isServiceEnabled() -> CoroutineScope(Dispatchers.Main).launch {
                val connected = withTimeoutOrNull(CONNECT_WAIT_MS) {
                    AgentAccessibilityService.connected.filterNotNull().first()
                }
                if (connected != null) connected.openAssistPanel() else openApp(app)
            }
            // オフのうちは操作できないので、手順の出るアプリ画面を開く
            else -> openApp(app)
        }
        finish()
    }

    private fun isServiceEnabled(): Boolean =
        Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { it.startsWith("$packageName/") }

    private fun openApp(context: Context) =
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private companion object {
        const val CONNECT_WAIT_MS = 1_500L
    }
}
