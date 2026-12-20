package app.manka.core

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The SHA-256 checksums of the downloaded files. The release publishes them next to the files
 * (version.json), so every download is checked before it is installed: a broken or tampered
 * archive is deleted and never handed over to the installer.
 */
object Hash {
    /** The length of a SHA-256 digest in hex characters. */
    const val LENGTH = 64

    private const val HEX = "0123456789abcdef"

    /** The digest of the stream, read in chunks: a big APK does not sit in memory. */
    fun of(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return hex(md.digest())
    }

    fun of(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun of(file: File): String = file.inputStream().use { of(it) }

    /** Lowercase hex: the form the release writes into version.json. */
    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    /**
     * The digest as the release writes it: lowercase hex. An optional "sha256:" prefix (the form
     * the GitHub API uses) is accepted. Null when the value is missing or malformed.
     */
    fun normalize(digest: String?): String? {
        val s = digest?.trim() ?: return null
        val bare = if (s.startsWith("sha256:", ignoreCase = true)) s.substring(7).trim() else s
        val lower = bare.lowercase()
        return if (lower.length == LENGTH && lower.all { it in HEX }) lower else null
    }

    /** True when the manifest carries a usable digest. */
    fun isValid(digest: String?): Boolean = normalize(digest) != null

    /**
     * Checks the file against the expected digest. Null when the file is intact, otherwise the
     * reason, in the words of the user. A file that does not match is deleted, so a tampered
     * download is never installed.
     */
    fun verify(file: File, expected: String?): String? {
        val want = normalize(expected)
            ?: return "the release does not publish a SHA-256 checksum, the download cannot be verified"
        if (!file.isFile) return "the downloaded file is missing"
        val actual = try {
            of(file)
        } catch (e: Exception) {
            return "cannot read the downloaded file: ${e.message}"
        }
        if (actual != want) {
            file.delete()
            return "the checksum does not match: expected $want, got $actual; the file is deleted"
        }
        return null
    }
}
