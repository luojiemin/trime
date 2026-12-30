/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.KimiKeyStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Per-provider Keystore AES/GCM storage. Kimi delegates to legacy store so existing saved keys keep working. */
@SuppressLint("NewApi")
class ProviderKeyStore(context: Context, private val providerId: AiProviderId) {
    private val appContext = context.applicationContext
    private val legacyKimi by lazy { KimiKeyStore(appContext) }
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): String? {
        if (providerId == AiProviderId.KIMI) return legacyKimi.load()
        val encoded = prefs.getString(keyField(), null) ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return runCatching {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size <= IV_BYTES) return@runCatching null
            val iv = bytes.copyOfRange(0, IV_BYTES)
            val cipherText = bytes.copyOfRange(IV_BYTES, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun save(key: String): Boolean {
        if (providerId == AiProviderId.KIMI) return legacyKimi.save(key)
        val clean = key.trim()
        if (clean.isEmpty()) {
            clear()
            return true
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val combined = cipher.iv + cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            prefs.edit().putString(keyField(), Base64.encodeToString(combined, Base64.NO_WRAP)).apply()
            true
        }.getOrDefault(false)
    }

    fun clear() {
        if (providerId == AiProviderId.KIMI) legacyKimi.clear() else prefs.edit().remove(keyField()).apply()
    }

    private fun keyField(): String = "${providerId.wire}_key_cipher"

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "trime_${providerId.wire}_api_key_v1"
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS_NAME = "trime_provider_keys_secure"
        const val IV_BYTES = 12
    }
}

data class ResolvedProviderEndpoint(
    val baseUrl: String,
    val model: String,
    val apiKey: String?,
)

object ProviderEndpointResolver {
    fun resolveFromValues(
        id: AiProviderId,
        prefsBaseUrl: String?,
        prefsModel: String?,
        storedKey: String?,
        envKey: String? = null,
        vision: Boolean = false,
    ): ResolvedProviderEndpoint {
        val base = prefsBaseUrl?.trim().orEmpty().ifBlank { AiProviderDefaults.defaultBaseUrl(id) }
        val model = AiProviderDefaults.resolveModel(id, prefsModel, vision)
        val key = storedKey?.trim()?.takeIf { it.isNotEmpty() } ?: envKey?.trim()?.takeIf { it.isNotEmpty() }
        return ResolvedProviderEndpoint(base, model, key)
    }

    fun resolve(context: Context, id: AiProviderId, vision: Boolean = false): ResolvedProviderEndpoint {
        val prefs = AppPrefs.defaultInstance().kimi
        val stored = ProviderKeyStore(context, id).load()
        val (base, modelRaw, envName) = when (id) {
            AiProviderId.KIMI -> Triple(prefs.baseUrl.getValue(), prefs.model.getValue(), "KIMI_API_KEY")
            AiProviderId.DEEPSEEK -> Triple(prefs.deepseekBaseUrl.getValue(), prefs.deepseekModel.getValue(), "DEEPSEEK_API_KEY")
            AiProviderId.GEMINI -> Triple(prefs.geminiBaseUrl.getValue(), prefs.geminiModel.getValue(), "GEMINI_API_KEY")
        }
        return resolveFromValues(id, base, modelRaw, stored, System.getenv(envName), vision)
    }
}

object AiProviders {
    fun create(id: AiProviderId): AiChatProvider = when (id) {
        AiProviderId.KIMI -> KimiChatProviderAdapter()
        AiProviderId.DEEPSEEK -> OpenAiCompatProvider(AiProviderId.DEEPSEEK)
        AiProviderId.GEMINI -> GeminiChatProvider()
    }
}
