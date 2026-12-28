package com.example.localagent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * オンラインAIのAPIキーをしまう場所。端末の外へ取り出せない Android Keystore の鍵で暗号化して保存する。
 * バックアップには入らず、アプリを消すと一緒に消える。
 */
class KeyVault(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("online_keys", Context.MODE_PRIVATE)

    fun has(provider: OnlineProvider): Boolean = preferences.contains(provider.name)

    /** 提供元に断られたキーか。入れ直すと消える。 */
    fun isRejected(provider: OnlineProvider): Boolean = preferences.getBoolean(provider.name + REJECTED, false)

    fun markRejected(provider: OnlineProvider) = preferences.edit { putBoolean(provider.name + REJECTED, true) }

    /** 保存できたら true。 */
    fun save(provider: OnlineProvider, key: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        val sealed = cipher.iv + cipher.doFinal(key.toByteArray())
        preferences.edit {
            putString(provider.name, Base64.encodeToString(sealed, Base64.NO_WRAP))
            remove(provider.name + REJECTED)
        }
        true
    } catch (e: GeneralSecurityException) {
        false
    }

    /** 読み出せなければ null。端末の鍵が作り直されたときなどは、入れ直してもらう。 */
    fun load(provider: OnlineProvider): String? {
        val sealed = preferences.getString(provider.name, null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES).decodeToString()
        } catch (e: GeneralSecurityException) {
            markRejected(provider)
            null
        }
    }

    fun delete(provider: OnlineProvider) = preferences.edit {
        remove(provider.name)
        remove(provider.name + REJECTED)
    }

    /** すべてのキーと、暗号化に使った鍵を消す。 */
    fun clear() {
        preferences.edit { clear() }
        try {
            store().deleteEntry(ALIAS)
        } catch (e: GeneralSecurityException) {
            // 暗号文はもう消してあるので、残っていても読めるものはない
        }
    }

    private fun store(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }

    private fun secretKey(): SecretKey {
        (store().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec) }.generateKey()
    }

    companion object {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "online_keys"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val REJECTED = "_rejected"

        /** 貼り付けで混ざる空白や改行を取り除く。キーとしてあり得ない形なら null。 */
        fun tidy(input: String): String? =
            input.filterNot { it.isWhitespace() }.takeIf { key -> key.length in 20..512 && key.all { it in '!'..'~' } }
    }
}
