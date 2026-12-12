package com.daytalk.app.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 基于 Android Keystore AES-256-GCM 的敏感凭证存储。
 * 所有 API Key / Secret 绝不明文落盘、绝不打印到日志、绝不进入云备份。
 */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun putSecret(key: String, plainValue: String) {
        val trimmed = plainValue.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(1 + iv.size + ciphertext.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ciphertext, 0, packed, 1 + iv.size, ciphertext.size)
        val encoded = Base64.encodeToString(packed, Base64.NO_WRAP)
        prefs.edit().putString(key, encoded).apply()
    }

    fun getSecret(key: String): String {
        val encoded = prefs.getString(key, null) ?: return ""
        return runCatching {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size < 14) return ""
            val ivLen = packed[0].toInt() and 0xFF
            if (1 + ivLen >= packed.size) return ""
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val ciphertext = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun hasSecret(key: String): Boolean = getSecret(key).isNotEmpty()

    fun maskedPreview(key: String): String {
        val raw = getSecret(key)
        if (raw.isEmpty()) return "未配置"
        return if (raw.length <= 8) "****" else "${raw.take(4)}••••${raw.takeLast(4)}"
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    companion object {
        private const val PREF_NAME = "daytalk_keystore_vault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "daytalk_aes256_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        const val KEY_BAIDU_APP_ID = "baidu_app_id"
        const val KEY_BAIDU_API_KEY = "baidu_api_key"
        const val KEY_BAIDU_SECRET_KEY = "baidu_secret_key"
        const val KEY_BAIDU_ACCESS_TOKEN = "baidu_access_token"
        const val KEY_BAIDU_TOKEN_EXPIRE_AT = "baidu_token_expire_at"
        const val KEY_DEEPSEEK_API_KEY = "deepseek_api_key"
        const val KEY_CLOUD_LLM_API_KEY = "cloud_llm_api_key"
        const val KEY_CLOUD_ASR_API_KEY = "cloud_asr_api_key"
    }

    fun getEffectiveCloudLlmApiKey(): String =
        getSecret(KEY_CLOUD_LLM_API_KEY).ifBlank { getSecret(KEY_DEEPSEEK_API_KEY) }
}
