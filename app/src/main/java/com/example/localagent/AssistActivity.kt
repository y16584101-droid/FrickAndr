package com.example.localagent

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 「デフォルトのデジタル アシスタント アプリ」としての入り口。自分では何も表示しない。
 * 今のアプリを切り替えずに済むよう、入力欄はユーザー補助サービスのウィンドウ [AssistPanel] として出す。
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = AgentAccessibilityService.connected.value
        if (service != null) {
            service.openAssistPanel()
        } else {
            // ユーザー補助がオフのうちは操作できないので、手順の出るアプリ画面を開く
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }
}
