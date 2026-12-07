package ai.mecka.security

import ai.mecka.pal.PalSecurityManager
import ai.mecka.runtime.StateManager
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import timber.log.Timber
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

/**
 * Android implementation of [PalSecurityManager] (docs/PAL_INTERFACES.md §4).
 *
 * - Keys are held in the Android Keystore and used for AES/GCM encryption.
 * - Earbud authentication checks a whitelist of MAC addresses stored in
 *   encrypted preferences; unknown earbuds can only be paired with an explicit
 *   registration call.
 * - Earbud keys are derived with PBKDF2-HMAC-SHA256 over the (salted) MAC
 *   address, and message authentication uses HMAC-SHA256.
 */
class SecurityManager(private val context: Context) : PalSecurityManager {

    private val stateManager: StateManager by lazy { StateManager.getInstance(context) }
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }

    // Encrypted SharedPreferences for secure storage
    private val masterKey: MasterKey by lazy {
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
    }

    private val securePrefs: SharedPreferences by lazy {
        EncryptedSharedPreferences.create(
            context,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val random = SecureRandom()

    fun initialize(): Boolean {
        Timber.d("SecurityManager initializing")
        return try {
            // Touch the encrypted store so provisioning errors surface early.
            securePrefs.contains(KEY_EARBUD_WHITELIST)
            if (!keyStore.containsAlias(DEFAULT_KEY_ALIAS)) {
                generateEncryptionKey(DEFAULT_KEY_ALIAS)
            }
            stateManager.setState("security_status", "initialized")
            true
        } catch (e: Exception) {
            Timber.e(e, "SecurityManager initialization failed")
            stateManager.setState("security_status", "failed")
            false
        }
    }

    // ---------------------------------------------------------------- keystore

    fun generateEncryptionKey(alias: String): Boolean {
        return try {
            if (keyStore.containsAlias(alias)) return true

            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE
            )

            val keyGenParameterSpec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build()

            keyGenerator.init(keyGenParameterSpec)
            keyGenerator.generateKey()
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to generate encryption key")
            false
        }
    }

    fun encryptData(alias: String, data: ByteArray): ByteArray? {
        return try {
            if (!keyStore.containsAlias(alias)) generateEncryptionKey(alias)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val secretKey = keyStore.getKey(alias, null) as SecretKey
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val encryptedData = cipher.doFinal(data)
            // Combine IV and encrypted data
            ByteArray(iv.size + encryptedData.size).apply {
                System.arraycopy(iv, 0, this, 0, iv.size)
                System.arraycopy(encryptedData, 0, this, iv.size, encryptedData.size)
            }
        } catch (e: Exception) {
            Timber.e(e, "Encryption failed")
            null
        }
    }

    fun decryptData(alias: String, encryptedData: ByteArray): ByteArray? {
        return try {
            if (encryptedData.size <= GCM_IV_SIZE) return null
            val iv = encryptedData.copyOfRange(0, GCM_IV_SIZE)
            val actualEncryptedData = encryptedData.copyOfRange(GCM_IV_SIZE, encryptedData.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            val secretKey = keyStore.getKey(alias, null) as SecretKey
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv))
            cipher.doFinal(actualEncryptedData)
        } catch (e: Exception) {
            Timber.e(e, "Decryption failed")
            null
        }
    }

    // ------------------------------------------------------- PalSecurityManager

    override fun encryptData(plaintext: ByteArray): ByteArray? =
        encryptData(DEFAULT_KEY_ALIAS, plaintext)

    override fun decryptData(ciphertext: ByteArray): ByteArray? =
        decryptData(DEFAULT_KEY_ALIAS, ciphertext)

    // ------------------------------------------------------------ secure storage

    override fun storeSecureValue(key: String, value: String): Boolean {
        return try {
            securePrefs.edit().putString(key, value).apply()
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to store secure value")
            false
        }
    }

    override fun retrieveSecureValue(key: String): String? {
        return try {
            securePrefs.getString(key, null)
        } catch (e: Exception) {
            Timber.e(e, "Failed to read secure value")
            null
        }
    }

    override fun removeSecureValue(key: String): Boolean {
        return try {
            securePrefs.edit().remove(key).apply()
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to remove secure value")
            false
        }
    }

    // -------------------------------------------------------- earbud whitelist

    /**
     * True when [macAddress] is a registered earbud.
     *
     * The whitelist is stored in encrypted preferences as a comma separated
     * list of normalised MAC addresses.
     */
    override fun validateEarbudAuthentication(macAddress: String): Boolean {
        val normalised = normaliseMac(macAddress) ?: return false
        val whitelist = earbudWhitelist()
        val authorised = whitelist.contains(normalised)
        if (!authorised) {
            Timber.w("Earbud ${maskMac(normalised)} is not whitelisted")
            stateManager.setState("last_earbud_auth", "denied")
        } else {
            stateManager.setState("last_earbud_auth", "granted")
        }
        return authorised
    }

    /** Adds [macAddress] to the trusted earbud whitelist. */
    fun registerEarbud(macAddress: String): Boolean {
        val normalised = normaliseMac(macAddress) ?: return false
        val updated = earbudWhitelist() + normalised
        return storeSecureValue(KEY_EARBUD_WHITELIST, updated.joinToString(","))
    }

    /** Removes [macAddress] from the trusted earbud whitelist. */
    fun revokeEarbud(macAddress: String): Boolean {
        val normalised = normaliseMac(macAddress) ?: return false
        val updated = earbudWhitelist() - normalised
        return storeSecureValue(KEY_EARBUD_WHITELIST, updated.joinToString(","))
    }

    fun getWhitelistedEarbuds(): Set<String> = earbudWhitelist()

    private fun earbudWhitelist(): Set<String> =
        retrieveSecureValue(KEY_EARBUD_WHITELIST)
            ?.split(',')
            ?.mapNotNull { normaliseMac(it) }
            ?.toSet()
            .orEmpty()

    // ---------------------------------------------------------- key derivation

    /**
     * Derives a stable key identifier for an earbud with PBKDF2-HMAC-SHA256.
     *
     * The MAC address is the password and a fixed application salt is used, so
     * the same earbud always yields the same identifier while the raw MAC is
     * not recoverable from the result.
     */
    override fun deriveKey(earbudId: String): String = deriveKeyFromEarbudMac(earbudId)

    fun deriveKeyFromEarbudMac(macAddress: String): String {
        val normalised = normaliseMac(macAddress) ?: macAddress.trim().uppercase()
        return try {
            val spec = PBEKeySpec(
                normalised.toCharArray(),
                KEY_DERIVATION_SALT,
                PBKDF2_ITERATIONS,
                KEY_LENGTH_BITS
            )
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val derived = factory.generateSecret(spec).encoded
            Base64.encodeToString(derived, Base64.NO_WRAP)
        } catch (e: Exception) {
            Timber.e(e, "Key derivation failed")
            // Deterministic fallback so callers never receive a raw MAC address.
            Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(normalised.toByteArray()),
                Base64.NO_WRAP
            )
        }
    }

    /** HMAC-SHA256 over [payload] keyed by the earbud-derived key. */
    fun signWithEarbudKey(macAddress: String, payload: ByteArray): ByteArray? {
        return try {
            val keyBytes = Base64.decode(deriveKeyFromEarbudMac(macAddress), Base64.NO_WRAP)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
            mac.doFinal(payload)
        } catch (e: Exception) {
            Timber.e(e, "HMAC computation failed")
            null
        }
    }

    /** Constant-time verification of an HMAC produced by [signWithEarbudKey]. */
    fun verifyEarbudSignature(macAddress: String, payload: ByteArray, signature: ByteArray): Boolean {
        val expected = signWithEarbudKey(macAddress, payload) ?: return false
        return MessageDigest.isEqual(expected, signature)
    }

    override fun generateSecureToken(length: Int): ByteArray {
        val safeLength = length.coerceIn(1, MAX_TOKEN_LENGTH)
        return ByteArray(safeLength).also { random.nextBytes(it) }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val SECURE_PREFS_NAME = "mecka_secure_prefs"
        private const val DEFAULT_KEY_ALIAS = "mecka_default_key"
        private const val KEY_EARBUD_WHITELIST = "earbud_whitelist"
        private const val GCM_IV_SIZE = 12
        private const val PBKDF2_ITERATIONS = 120_000
        private const val KEY_LENGTH_BITS = 256
        private const val MAX_TOKEN_LENGTH = 1024
        private val KEY_DERIVATION_SALT = "mecka-earbud-key-v1".toByteArray()

        private var instance: SecurityManager? = null

        fun getInstance(context: Context): SecurityManager {
            return instance ?: synchronized(this) {
                instance ?: SecurityManager(context).also {
                    instance = it
                }
            }
        }

        /** Normalises `aa:bb:cc:dd:ee:ff` / `aabbccddeeff` to uppercase colon form. */
        fun normaliseMac(macAddress: String): String? {
            val hex = macAddress.replace(":", "").replace("-", "").trim()
            if (hex.length != 12 || hex.any { it.digitToIntOrNull(16) == null }) return null
            return hex.uppercase().chunked(2).joinToString(":")
        }

        /** Masks all but the last two octets for safe logging. */
        fun maskMac(macAddress: String): String {
            val parts = macAddress.split(":")
            if (parts.size < 2) return "**:**"
            return "**:**:**:**:${parts[parts.size - 2]}:${parts.last()}"
        }
    }
}
