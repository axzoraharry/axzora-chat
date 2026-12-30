package app.axzora.chat.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object AppLockPreferenceManager {

    private const val PREFS_NAME = "bitchat_applock"
    private const val KEY_ENABLED = "app_lock_enabled"
    private const val KEY_PIN_HASH = "pin_hash"
    private const val KEY_PIN_SALT = "pin_salt"
    private const val KEY_PIN_LENGTH = "pin_length"
    private const val KEY_SETUP_PROMPT_SHOWN = "setup_prompt_shown"
    private const val KEY_FAILED_ATTEMPTS = "pin_failed_attempts"
    private const val KEY_COOLDOWN_END_MS = "pin_cooldown_end_ms"

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        prefs = EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun isEnabled(): Boolean = prefs?.getBoolean(KEY_ENABLED, false) ?: false

    fun setEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ENABLED, enabled)?.apply()
        AppLockManager.refreshLockEnabled()
    }

    fun hasPinSet(): Boolean = prefs?.getString(KEY_PIN_HASH, null) != null

    fun hasShownSetupPrompt(): Boolean = prefs?.getBoolean(KEY_SETUP_PROMPT_SHOWN, false) ?: false

    fun markSetupPromptShown() {
        prefs?.edit()?.putBoolean(KEY_SETUP_PROMPT_SHOWN, true)?.apply()
    }

    fun getPinLength(): Int = prefs?.getInt(KEY_PIN_LENGTH, 6)?.coerceIn(4, 12) ?: 6

    fun getFailedAttempts(): Int = prefs?.getInt(KEY_FAILED_ATTEMPTS, 0)?.coerceAtLeast(0) ?: 0

    fun setFailedAttempts(count: Int) {
        prefs?.edit()?.putInt(KEY_FAILED_ATTEMPTS, count.coerceAtLeast(0))?.apply()
    }

    fun getCooldownEndTimeMs(): Long = prefs?.getLong(KEY_COOLDOWN_END_MS, 0L)?.coerceAtLeast(0L) ?: 0L

    fun setCooldownEndTimeMs(timestampMs: Long) {
        prefs?.edit()?.putLong(KEY_COOLDOWN_END_MS, timestampMs.coerceAtLeast(0L))?.apply()
    }

    fun resetLockoutState() {
        prefs?.edit()
            ?.remove(KEY_FAILED_ATTEMPTS)
            ?.remove(KEY_COOLDOWN_END_MS)
            ?.apply()
    }

    fun savePin(pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = hashPin(pin, salt)
        prefs?.edit()
            ?.putString(KEY_PIN_HASH, Base64.encodeToString(hash, Base64.DEFAULT))
            ?.putString(KEY_PIN_SALT, Base64.encodeToString(salt, Base64.DEFAULT))
            ?.putInt(KEY_PIN_LENGTH, pin.length)
            ?.remove(KEY_FAILED_ATTEMPTS)
            ?.remove(KEY_COOLDOWN_END_MS)
            ?.apply()
    }

    fun verifyPin(pin: String): Boolean {
        val saltStr = prefs?.getString(KEY_PIN_SALT, null) ?: return false
        val hashStr = prefs?.getString(KEY_PIN_HASH, null) ?: return false
        val salt = Base64.decode(saltStr, Base64.DEFAULT)
        val storedHash = Base64.decode(hashStr, Base64.DEFAULT)
        val inputHash = hashPin(pin, salt)
        return MessageDigest.isEqual(storedHash, inputHash)
    }

    fun clearPin() {
        prefs?.edit()
            ?.remove(KEY_PIN_HASH)
            ?.remove(KEY_PIN_SALT)
            ?.remove(KEY_PIN_LENGTH)
            ?.remove(KEY_FAILED_ATTEMPTS)
            ?.remove(KEY_COOLDOWN_END_MS)
            ?.apply()
    }

    private fun hashPin(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 100_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}
