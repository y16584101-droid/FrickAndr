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

    /** 端末の中とオンラインを行き来しても、端末の中の選び方を忘れないためのもの。 */
    var localMode: ModelMode
        get() = ModelMode.entries.firstOrNull { it.name == preferences.getString(KEY_LOCAL, null) } ?: ModelMode.AUTO
        set(value) = preferences.edit { putString(KEY_LOCAL, value.name) }

    var provider: OnlineProvider
        get() = OnlineProvider.entries.firstOrNull { it.name == preferences.getString(KEY_PROVIDER, null) } ?: OnlineProvider.GEMINI
        set(value) = preferences.edit { putString(KEY_PROVIDER, value.name) }

    fun onlineModel(provider: OnlineProvider): OnlineModel {
        val id = preferences.getString(KEY_ONLINE_MODEL + provider.name, null)
        return provider.models.firstOrNull { it.id == id } ?: provider.models.first()
    }

    fun setOnlineModel(provider: OnlineProvider, model: OnlineModel) =
        preferences.edit { putString(KEY_ONLINE_MODEL + provider.name, model.id) }

    /** 最初の状態に戻す。 */
    fun clear() = preferences.edit { clear() }

    private companion object {
        const val KEY_MODE = "mode"
        const val KEY_MODEL = "model"
        const val KEY_LOCAL = "local_mode"
        const val KEY_PROVIDER = "provider"
        const val KEY_ONLINE_MODEL = "online_model_"
    }
}
