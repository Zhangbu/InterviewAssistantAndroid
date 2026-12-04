package com.interviewassistant.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val DEFAULT_DEEPSEEK_MODEL = "deepseek-flash"

internal data class Credentials(
    val deepSeekKey: String = "",
    val model: String = DEFAULT_DEEPSEEK_MODEL,
    val doubaoAppId: String = "",
    val doubaoToken: String = "",
    val doubaoResource: String = "",
)

internal class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("provider_credentials", Context.MODE_PRIVATE)

    fun load(): Credentials {
        val encoded = prefs.getString("credentials", null) ?: return Credentials()
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
        val json = JSONObject(String(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE), Charsets.UTF_8))
        return Credentials(
            json.optString("deepSeekKey"), json.optString("model").trim().ifBlank { DEFAULT_DEEPSEEK_MODEL },
            json.optString("doubaoAppId"), json.optString("doubaoToken"), json.optString("doubaoResource"),
        )
    }

    @android.annotation.SuppressLint("UseKtx") // Require commit's success result before confirming save.
    fun save(value: Credentials) {
        val json = JSONObject()
            .put("deepSeekKey", value.deepSeekKey)
            .put("model", value.model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL })
            .put("doubaoAppId", value.doubaoAppId)
            .put("doubaoToken", value.doubaoToken)
            .put("doubaoResource", value.doubaoResource)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV_SIZE)
        val encrypted = cipher.iv + cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("credentials", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val params = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(params) }
            .generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "interview_assistant_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
