package dev.phrasematch.android.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** The [SessionCredentialStore] that keeps sessions in the Android Keystore's
 *  protection (GH-164, part of #4).
 *
 *  The credential itself is encrypted with AES/GCM/NoPadding under a 256-bit
 *  key that lives in the `AndroidKeyStore` provider and never leaves it, so
 *  the encrypted file — sitting under `noBackupFilesDir` — exposes nothing
 *  readable to app files or backups. Each file holds the 12-byte IV the
 *  cipher generated for that write, followed by the GCM ciphertext of the
 *  [StoredSession]'s JSON. One file per backend, named with the lower-case
 *  hex SHA-256 of `BackendEndpoint.backendKey`, written atomically with
 *  [AtomicFile] on [Dispatchers.IO].
 *
 *  A file that cannot be decrypted — altered bytes, a truncated write, a key
 *  the device no longer holds — or parsed is not trusted: [read] deletes it
 *  and returns null, so the next sign-in starts clean instead of retrying a
 *  file that can never be read. A [kotlinx.coroutines.CancellationException]
 *  from the caller is never swallowed and never deletes anything. */
class KeystoreSessionCredentialStore(
    context: Context,
    private val directory: File = File(context.noBackupFilesDir, "sessions"),
    private val keyAlias: String = "phrasematch.session",
) : SessionCredentialStore {

    private val json = Json {
        // The file is this store's own local format, not a wire contract:
        // a field a newer version added must not make an older app discard
        // the session it cannot read.
        ignoreUnknownKeys = true
    }

    override suspend fun read(backendKey: String): StoredSession? =
        withContext(Dispatchers.IO) {
            val file = File(directory, fileName(backendKey))
            val bytes = try {
                // AtomicFile's readFully recovers a write that was
                // interrupted before finishWrite, so a stale .bak is read
                // instead of a half-written file.
                AtomicFile(file).readFully()
            } catch (missing: java.io.FileNotFoundException) {
                // No file for this backend: nothing to delete, nothing to read.
                return@withContext null
            }
            try {
                if (bytes.size <= IV_LENGTH_BYTES) {
                    // Not even a full IV: the file cannot hold a ciphertext.
                    error("session file ${file.name} is ${bytes.size} bytes, too short")
                }
                val plaintext = Cipher.getInstance(CIPHER_TRANSFORMATION).run {
                    init(
                        Cipher.DECRYPT_MODE,
                        sessionKey(),
                        GCMParameterSpec(TAG_LENGTH_BITS, bytes, 0, IV_LENGTH_BYTES),
                    )
                    doFinal(bytes, IV_LENGTH_BYTES, bytes.size - IV_LENGTH_BYTES)
                }
                json.decodeFromString(
                    StoredSession.serializer(),
                    plaintext.toString(Charsets.UTF_8),
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                // GeneralSecurityException (a GCM tag mismatch from altered
                // bytes) or a SerializationException: the file is
                // untrustworthy, so it goes — through AtomicFile, so a stale
                // .bak goes with it.
                AtomicFile(file).delete()
                null
            }
        }

    override suspend fun write(backendKey: String, session: StoredSession) =
        withContext(Dispatchers.IO) {
            val plaintext = json
                .encodeToString(StoredSession.serializer(), session)
                .toByteArray(Charsets.UTF_8)
            // Encrypting with the Keystore key and no explicit IV makes the
            // provider generate a fresh random IV per write; cipher.iv then
            // reports it so the file can carry it for decryption.
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, sessionKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)

            check(directory.isDirectory || directory.mkdirs()) {
                "cannot create the session directory ${directory.absolutePath}"
            }
            val atomicFile = AtomicFile(File(directory, fileName(backendKey)))
            val stream = atomicFile.startWrite()
            try {
                stream.write(iv)
                stream.write(ciphertext)
                atomicFile.finishWrite(stream)
            } catch (failure: Exception) {
                // failWrite removes the half-written file, so a failed write
                // can never leave a file read() would hand back as corrupt.
                atomicFile.failWrite(stream)
                throw failure
            }
            Unit
        }

    override suspend fun clear(backendKey: String): Unit =
        withContext(Dispatchers.IO) {
            // AtomicFile.delete removes the session file and any .bak or
            // .new side file an interrupted write may have left behind.
            AtomicFile(File(directory, fileName(backendKey))).delete()
            Unit
        }

    /** The lower-case hex SHA-256 of the backend key: one fixed-length file
     *  name per backend that leaks neither the key's spelling nor its
     *  length. */
    private fun fileName(backendKey: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(backendKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** The AES-256 GCM key under [keyAlias] in the `AndroidKeyStore`
     *  provider, generated on first use. */
    private fun sessionKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val CIPHER_TRANSFORMATION =
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"

        /** The IV length the AndroidKeyStore provider generates for GCM. */
        const val IV_LENGTH_BYTES = 12

        /** The GCM authentication tag length in bits. */
        const val TAG_LENGTH_BITS = 128
    }
}