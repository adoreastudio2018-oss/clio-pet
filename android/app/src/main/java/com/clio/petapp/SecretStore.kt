package com.clio.petapp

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
 * API 키 암호화 보관소 (2주차).
 * Android Keystore의 AES-256-GCM 키로 암호화해 SharedPreferences에 암호문만 저장한다.
 * 평문 키는 코드·문서·로그 어디에도 남기지 않는다.
 */
object SecretStore {

    private const val PREFS = "secret_store"
    private const val KEY_ALIAS = "clio_pet_api_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun setKey(ctx: Context, id: ProviderId, plain: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val stored = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        prefs(ctx).edit().putString("key_${id.name}", stored).apply()
    }

    fun getKey(ctx: Context, id: ProviderId): String? {
        val stored = prefs(ctx).getString("key_${id.name}", null) ?: return null
        return try {
            val parts = stored.split(":")
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (e: Exception) {
            // 키스토어 키가 바뀌었거나 암호문이 깨진 경우 — 키 없음으로 취급
            null
        }
    }

    fun hasKey(ctx: Context, id: ProviderId): Boolean =
        prefs(ctx).contains("key_${id.name}")

    fun clearKey(ctx: Context, id: ProviderId) {
        prefs(ctx).edit().remove("key_${id.name}").apply()
    }

    /** 설정 화면 표시용 마스킹: "••••abcd" (마지막 4자만) */
    fun masked(ctx: Context, id: ProviderId): String? {
        val key = getKey(ctx, id) ?: return null
        return if (key.length <= 4) "••••" else "••••" + key.takeLast(4)
    }
}
