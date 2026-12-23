package dev.phrasematch.android.account

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-164 (issue #253): the Keystore-backed session credential store, on a
 * real device keystore and real files. Every acceptance criterion maps to a
 * test here:
 *
 * - AC1, "a session written by one store instance is read back equal by a
 *   second instance over the same directory":
 *   [sessionSurvivesANewInstance] — the ticket's own example: write for
 *   `https://pilot.example.org`, then a fresh store instance over the same
 *   directory reads the same [StoredSession] back;
 * - AC2, "the stored file's bytes do not contain the credential string":
 *   [fileDoesNotContainTheCredential] — the file sits at the store's default
 *   `noBackupFilesDir/sessions` location under the lower-case hex SHA-256 of
 *   the backend key (the expected name is spelled out, not recomputed with
 *   the implementation's own code), and the credential appears nowhere in
 *   its raw bytes;
 * - AC3, "a session written for one backendKey is not returned for another":
 *   [backendsAreSeparate] — two backends keep two sessions and each read
 *   returns its own;
 * - AC4, "a file with altered bytes reads as null and is deleted":
 *   [corruptFileReadsAsNullAndIsDeleted] — one flipped ciphertext byte makes
 *   the GCM tag mismatch, and the unreadable file is removed;
 * - AC5, "clear(backendKey) makes read return null":
 *   [clearRemovesTheSession].
 *
 * Every test uses its own directory and its own keystore alias — the alias
 * is derived from a per-test-class UUID, and JUnit4 builds a fresh class
 * instance per test method — so no test can read another's files or reuse
 * another's key, and [cleanUp] removes each test's directory afterwards.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreSessionCredentialStoreTest {

    private val targetContext: Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    /** Per-test keystore alias: a fresh class instance per test method gets
     *  a fresh UUID, so two tests never share a key. */
    private val keyAlias: String = "phrasematch.session.test-${UUID.randomUUID()}"

    private val directories = mutableListOf<File>()

    @After
    fun cleanUp() {
        directories.forEach { it.deleteRecursively() }
    }

    private fun newDirectory(): File =
        File(targetContext.noBackupFilesDir, "session-store-tests/${UUID.randomUUID()}")
            .also { directories.add(it) }

    private fun newStore(directory: File): KeystoreSessionCredentialStore =
        KeystoreSessionCredentialStore(targetContext, directory, keyAlias)

    private fun session(
        principalId: String = UUID.randomUUID().toString(),
        credential: String = "credential-${UUID.randomUUID()}",
        expiresAt: String = "2026-12-23T00:00:00Z",
        isAccount: Boolean = false,
    ) = StoredSession(principalId, credential, expiresAt, isAccount)

    @Test
    fun sessionSurvivesANewInstance() = runBlocking {
        // AC1, and the ticket's example verbatim.
        val directory = newDirectory()
        val writer = newStore(directory)
        val session = session()
        writer.write("https://pilot.example.org", session)

        val reader = KeystoreSessionCredentialStore(targetContext, directory, keyAlias)
        assertEquals(session, reader.read("https://pilot.example.org"))
    }

    @Test
    fun fileDoesNotContainTheCredential() = runBlocking {
        // AC2. The store is built with its default directory, so this also
        // pins the layout: noBackupFilesDir/sessions/<sha-256 hex of the
        // backend key>. The expected file name is the SHA-256 of
        // "https://pilot.example.org" spelled out here, not recomputed with
        // the implementation's code.
        val store = KeystoreSessionCredentialStore(targetContext, keyAlias = keyAlias)
        directories.add(File(targetContext.noBackupFilesDir, "sessions"))
        val credential = "cred-${UUID.randomUUID()}-must-not-appear-in-the-file"
        store.write(
            "https://pilot.example.org",
            session(credential = credential),
        )

        val expectedFile = File(
            File(targetContext.noBackupFilesDir, "sessions"),
            "4c778e98a119323790b6461068ba9dcea7a988954bfacf409929a2da2a835108",
        )
        assertTrue("expected session file ${expectedFile.absolutePath} to exist", expectedFile.isFile)
        val bytes = expectedFile.readBytes()
        assertTrue(bytes.isNotEmpty())
        // Latin-1 maps each byte to one character, so this searches the
        // file's raw bytes for the credential's exact UTF-8 bytes.
        val rawText = String(bytes, Charsets.ISO_8859_1)
        assertFalse(
            "the stored file must not contain the credential string",
            rawText.contains(credential),
        )
        // The file still round-trips through a second instance.
        val reader = KeystoreSessionCredentialStore(targetContext, keyAlias = keyAlias)
        assertNotNull(reader.read("https://pilot.example.org"))
    }

    @Test
    fun backendsAreSeparate() = runBlocking {
        // AC3.
        val directory = newDirectory()
        val store = newStore(directory)
        val pilotSession = session()
        val otherSession = session(
            principalId = UUID.randomUUID().toString(),
            credential = "another-credential-${UUID.randomUUID()}",
            expiresAt = "2027-01-01T00:00:00Z",
            isAccount = true,
        )
        store.write("https://pilot.example.org", pilotSession)
        store.write("https://other.example.org", otherSession)

        assertEquals(pilotSession, store.read("https://pilot.example.org"))
        assertEquals(otherSession, store.read("https://other.example.org"))

        val files = directory.listFiles().orEmpty()
        assertEquals("one file per backend", 2, files.size)
        assertTrue(
            files.any { it.name == "4c778e98a119323790b6461068ba9dcea7a988954bfacf409929a2da2a835108" },
        )
        assertTrue(
            files.any { it.name == "ecee8e8676771d356c3b42991cc17a7c5afbf751c222cdb03d68b42d94b0cfd4" },
        )
    }

    @Test
    fun corruptFileReadsAsNullAndIsDeleted() = runBlocking {
        // AC4.
        val directory = newDirectory()
        val store = newStore(directory)
        val backendKey = "https://pilot.example.org"
        store.write(backendKey, session())

        val file = directory.listFiles()!!.single()
        val bytes = file.readBytes()
        // Flip the last byte — inside the GCM authentication tag — so the
        // file is the right size and shape but cannot decrypt.
        val altered = bytes.copyOf()
        altered[altered.size - 1] = (altered[altered.size - 1].toInt() xor 0xFF).toByte()
        file.writeBytes(altered)

        assertNull(store.read(backendKey))
        assertFalse("the unreadable file must be deleted", file.exists())
        assertNull(store.read(backendKey))
    }

    @Test
    fun clearRemovesTheSession() = runBlocking {
        // AC5.
        val directory = newDirectory()
        val store = newStore(directory)
        val backendKey = "https://pilot.example.org"
        store.write(backendKey, session())
        assertNotNull(store.read(backendKey))

        store.clear(backendKey)

        assertNull(store.read(backendKey))
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }
}