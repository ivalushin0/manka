package app.manka

import app.manka.core.Hash
import app.manka.core.Updater
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/**
 * The checksums of the release: a download is installed only when it matches the manifest.
 * The manifests of the old builds carry no checksums, and such a release is not installed.
 */
class UpdateIntegrityTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** sha256 of nothing and of "abc". */
    private val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private fun file(bytes: ByteArray): File {
        val f = File.createTempFile("manka", ".bin")
        f.deleteOnExit()
        f.writeBytes(bytes)
        return f
    }

    @Test
    fun digestOfKnownBytes() {
        assertEquals(empty, Hash.of(ByteArray(0)))
        assertEquals(abc, Hash.of("abc".toByteArray()))
    }

    @Test
    fun digestOfStream() {
        assertEquals(abc, Hash.of(ByteArrayInputStream("abc".toByteArray())))
    }

    @Test
    fun digestOfFile() {
        assertEquals(abc, Hash.of(file("abc".toByteArray())))
    }

    @Test
    fun normalizeAcceptsTheUsualForms() {
        assertEquals(abc, Hash.normalize(abc))
        assertEquals(abc, Hash.normalize(abc.uppercase()))
        assertEquals(abc, Hash.normalize("sha256:$abc"))
        assertEquals(abc, Hash.normalize("  $abc  "))
        assertTrue(Hash.isValid(abc))
    }

    @Test
    fun normalizeRejectsMalformed() {
        assertNull(Hash.normalize(null))
        assertNull(Hash.normalize(""))
        assertNull(Hash.normalize("   "))
        assertNull(Hash.normalize("sha256:"))
        assertNull(Hash.normalize(abc.dropLast(1)))
        assertNull(Hash.normalize(abc + "0"))
        assertNull(Hash.normalize("z" + abc.substring(1)))
        assertFalse(Hash.isValid(null))
        assertFalse(Hash.isValid("not-a-digest"))
    }

    @Test
    fun verifyAcceptsTheMatchingDigest() {
        val f = file("abc".toByteArray())
        assertNull(Hash.verify(f, abc))
        assertTrue(f.exists())
        assertNull(Hash.verify(f, "sha256:${abc.uppercase()}"))
    }

    /** A download that does not match is deleted: it is never installed. */
    @Test
    fun verifyDeletesTheFileOnMismatch() {
        val f = file("abc".toByteArray())
        val problem = Hash.verify(f, "0".repeat(64))
        assertNotNull(problem)
        assertTrue(problem!!.contains("does not match"))
        assertFalse(f.exists())
    }

    /** Without a checksum the download cannot be checked, and it is not installed either. */
    @Test
    fun verifyRefusesAMissingDigest() {
        val f = file("abc".toByteArray())
        val problem = Hash.verify(f, null)
        assertNotNull(problem)
        assertTrue(problem!!.contains("does not publish"))
    }

    /** The manifests of the old builds carry no checksums: such a release is not installed. */
    @Test
    fun manifestWithoutChecksums() {
        val info = json.decodeFromString(
            Updater.Info.serializer(),
            """{"versionCode":7,"versionName":"0.1.0","apk":"Manka-0.1.0.apk","module":"Manka-module-0.1.0.zip","changes":["a"]}""",
        )
        assertNull(info.apkSha256)
        assertNull(info.moduleSha256)
        assertNull(Hash.normalize(info.apkSha256))
        assertNull(Hash.normalize(info.moduleSha256))
        // the client refuses a download it cannot check
        assertNotNull(Hash.verify(file("abc".toByteArray()), info.apkSha256))
        assertNotNull(Hash.verify(file("abc".toByteArray()), info.moduleSha256))
    }

    @Test
    fun manifestWithChecksums() {
        val info = json.decodeFromString(
            Updater.Info.serializer(),
            """{"versionCode":7,"versionName":"0.1.0","apk":"Manka-0.1.0.apk","module":"Manka-module-0.1.0.zip","apkSha256":"$abc","moduleSha256":"sha256:${empty.uppercase()}","changes":["a","b"]}""",
        )
        assertEquals(abc, Hash.normalize(info.apkSha256))
        assertEquals(empty, Hash.normalize(info.moduleSha256))
        assertEquals(listOf("a", "b"), info.changes)
    }

    @Test
    fun manifestWithAMalformedChecksum() {
        val info = json.decodeFromString(
            Updater.Info.serializer(),
            """{"versionCode":7,"versionName":"0.1.0","apk":"Manka-0.1.0.apk","apkSha256":"not-a-digest","moduleSha256":"${abc.dropLast(1)}"}""",
        )
        assertNull(Hash.normalize(info.apkSha256))
        assertNull(Hash.normalize(info.moduleSha256))
    }
}
