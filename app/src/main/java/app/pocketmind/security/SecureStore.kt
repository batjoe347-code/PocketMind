package app.pocketmind.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encryption at rest with a key held in the Android Keystore (AES-256-GCM via Jetpack Security).
 * Used for memory and connector tokens. Also: password-based encrypted export/import of memory.
 */
class SecureStore(private val context: Context) {
    private val masterKey: MasterKey by lazy {
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    }

    fun readText(file: File): String? = runCatching {
        if (!file.exists()) return null
        EncryptedFile.Builder(context, file, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB).build()
            .openFileInput().use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrNull()

    /** Atomic-ish write: EncryptedFile cannot overwrite, so write a temp file and rename it. */
    fun writeText(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        tmp.delete()
        EncryptedFile.Builder(context, tmp, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB).build()
            .openFileOutput().use { it.write(text.toByteArray(Charsets.UTF_8)) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun prefs(name: String): SharedPreferences = EncryptedSharedPreferences.create(
        context, name, masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    companion object {
        private val MAGIC = "PMX1".toByteArray()

        /** Password-encrypted export: "PMX1" | salt(16) | iv(12) | AES-256-GCM(PBKDF2-HMAC-SHA256, 210k rounds). */
        fun encryptExport(plain: ByteArray, password: CharArray): ByteArray {
            val rnd = SecureRandom()
            val salt = ByteArray(16).also { rnd.nextBytes(it) }
            val iv = ByteArray(12).also { rnd.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
            return MAGIC + salt + iv + c.doFinal(plain)
        }

        fun decryptExport(data: ByteArray, password: CharArray): ByteArray {
            require(data.size > 32 && data.copyOfRange(0, 4).contentEquals(MAGIC)) { "Not a PocketMind export" }
            val salt = data.copyOfRange(4, 20)
            val iv = data.copyOfRange(20, 32)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
            return c.doFinal(data.copyOfRange(32, data.size))
        }

        private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
            val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val k = f.generateSecret(PBEKeySpec(password, salt, 210_000, 256)).encoded
            return SecretKeySpec(k, "AES")
        }
    }
}
