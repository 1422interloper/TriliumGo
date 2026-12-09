package interloper.io.triliumgo.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Small secrets (the sync document secret), encrypted at rest. */
interface SecretStore {
    suspend fun read(name: String): String?
    suspend fun write(name: String, value: String)
    suspend fun delete(name: String)
}

/**
 * Encrypts with an AES-GCM key that lives in the Android Keystore and never leaves it; only the
 * ciphertext is stored, in [dataStore]. The key needs no user authentication, because background
 * sync must work while the phone is locked.
 *
 * Keystore keys are not backed up, so a secret restored from a backup cannot be decrypted: [read]
 * then returns null and the app asks to reconnect.
 */
class KeystoreSecretStore(private val dataStore: DataStore<Preferences>) : SecretStore {
    override suspend fun read(name: String): String? {
        val stored = dataStore.data.first()[key(name)] ?: return null
        return runCatching {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, IV_SIZE))
            String(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE), Charsets.UTF_8)
        }.getOrNull()
    }

    override suspend fun write(name: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        dataStore.edit { it[key(name)] = Base64.encodeToString(sealed, Base64.NO_WRAP) }
    }

    override suspend fun delete(name: String) {
        dataStore.edit { it.remove(key(name)) }
    }

    private fun key(name: String) = stringPreferencesKey("secret.$name")

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "trilium-go-secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
