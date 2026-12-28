package com.example.localagent

import android.content.Context
import androidx.core.content.edit

/** 選んだモデルを覚えておく。アシスタントとして呼び出したときも、アプリ画面と同じモデルを使う。 */
class AgentSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("agent", Context.MODE_PRIVATE)

    var mode: ModelMode
        get() = ModelMode.entries.firstOrNull { it.name == preferences.getString(KEY_MODE, null) } ?: ModelMode.AUTO
        set(value) = preferences.edit { putString(KEY_MODE, value.name) }

    var modelPath: String?
        get() = preferences.getString(KEY_MODEL, null)
        set(value) = preferences.edit { putString(KEY_MODEL, value) }

    /** 最初の状態に戻す。 */
    fun clear() = preferences.edit { clear() }

    private companion object {
        const val KEY_MODE = "mode"
        const val KEY_MODEL = "model"
    }
}
