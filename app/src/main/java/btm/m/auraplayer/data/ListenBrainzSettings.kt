// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val LISTENBRAINZ_DEFAULT_API = "https://api.listenbrainz.org"

internal data class ListenBrainzConfig(
    val enabled: Boolean = false,
    val apiRoot: String = LISTENBRAINZ_DEFAULT_API,
    val userName: String = "",
    val tokenPresent: Boolean = false,
)

/** ListenBrainz credentials live outside AuraSettings; the token is encrypted with Android Keystore. */
internal class ListenBrainzSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aura.listenbrainz", Context.MODE_PRIVATE)
    var state by mutableStateOf(read())
        private set

    fun token(): String = decrypt(prefs.getString(KEY_TOKEN, null).orEmpty())

    fun update(enabled: Boolean = state.enabled, apiRoot: String = state.apiRoot, userName: String = state.userName) {
        val root = apiRoot.trim().trimEnd('/').ifBlank { LISTENBRAINZ_DEFAULT_API }
        prefs.edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_API_ROOT, root)
            .putString(KEY_USER, userName.trim())
            .apply()
        state = read()
    }

    fun saveToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN).apply()
        } else {
            prefs.edit().putString(KEY_TOKEN, encrypt(trimmed)).apply()
        }
        state = read()
    }

    fun clearToken() {
        prefs.edit().remove(KEY_TOKEN).remove(KEY_USER).apply()
        state = read()
    }

    private fun read() = ListenBrainzConfig(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        apiRoot = prefs.getString(KEY_API_ROOT, LISTENBRAINZ_DEFAULT_API).orEmpty().ifBlank { LISTENBRAINZ_DEFAULT_API },
        userName = prefs.getString(KEY_USER, "").orEmpty(),
        tokenPresent = !prefs.getString(KEY_TOKEN, null).isNullOrBlank(),
    )

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return "${Base64.encodeToString(cipher.iv, Base64.NO_WRAP)}:${Base64.encodeToString(encrypted, Base64.NO_WRAP)}"
    }

    private fun decrypt(payload: String): String = runCatching {
        if (payload.isBlank()) return ""
        val parts = payload.split(':')
        if (parts.size != 2) return ""
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        }
    }.getOrDefault("")

    companion object {
        private const val KEY_ALIAS = "aura.listenbrainz.token"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_API_ROOT = "api_root"
        private const val KEY_USER = "user_name"
        private const val KEY_TOKEN = "token"
    }
}
