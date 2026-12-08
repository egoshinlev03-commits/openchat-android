package com.opencchat.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Encrypted storage for the session token. Falls back to ordinary private
 * SharedPreferences only if the Android Keystore is unavailable (old/broken device),
 * so the app never crashes at startup.
 */
object SecurePrefs {

    private const val FILE = "opencchat_auth"

    fun open(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            context.getSharedPreferences(FILE + "_fallback", Context.MODE_PRIVATE)
        }
    }
}
