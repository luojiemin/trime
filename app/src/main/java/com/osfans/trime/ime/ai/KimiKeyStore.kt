/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the user-entered API key outside default AppPrefs using an Android
 * Keystore AES/GCM key. Plaintext is never written to preferences or logs.
 */
@SuppressLint("NewApi")
class KimiKeyStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): String? {
        val encoded = prefs.getString(KEY_CIPHER, null)
        if (!encoded.isNullOrBlank()) {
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
        return prefs.getString(KEY_FALLBACK_B64, null)?.let { encodedLegacy ->
            runCatching { String(Base64.decode(encodedLegacy, Base64.NO_WRAP), Charsets.UTF_8).ifBlank { null } }.getOrNull()
        }
    }

    fun save(key: String): Boolean {
        val clean = key.trim()
        if (clean.isEmpty()) {
            clear()
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
                val iv = cipher.iv
                val cipherText = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
                val combined = iv + cipherText
                prefs.edit()
                    .remove(KEY_FALLBACK_B64)
                    .putString(KEY_CIPHER, Base64.encodeToString(combined, Base64.NO_WRAP))
                    .apply()
                true
            }.getOrDefault(false)
        } else {
            prefs.edit()
                .remove(KEY_CIPHER)
                .putString(KEY_FALLBACK_B64, Base64.encodeToString(clean.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .apply()
            true
        }
    }

    fun clear() {
        prefs.edit().remove(KEY_CIPHER).remove(KEY_FALLBACK_B64).apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "trime_kimi_secure"
        private const val KEY_CIPHER = "kimi_key_cipher"
        private const val KEY_FALLBACK_B64 = "kimi_key_fallback_b64"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "trime_kimi_api_key_v1"
        private const val IV_BYTES = 12
    }
}
