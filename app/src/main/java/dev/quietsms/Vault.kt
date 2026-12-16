package dev.quietsms

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-protected backup files. AES-256-GCM with a key from PBKDF2-HMAC-SHA256 (random salt, 600k rounds).
 * The header (magic, rounds, salt) is authenticated, so any change to the file or a wrong password fails.
 * The password is never stored; there is no recovery without it. Pure JVM: covered by unit tests.
 *
 * File: "QSMSENC1" | rounds (4 bytes) | salt (16) | iv (12) | ciphertext + tag. Plaintext is gzip'd JSON lines.
 */
object Vault {
    private val MAGIC = "QSMSENC1".toByteArray(Charsets.US_ASCII)
    const val ROUNDS = 600_000
    private const val MIN_ROUNDS = 10_000
    private const val MAX_ROUNDS = 10_000_000
    private const val SALT = 16
    private const val IV = 12
    const val MIN_PASSWORD = 8

    class BadFileException(msg: String) : Exception(msg)

    fun encrypt(plain: ByteArray, password: CharArray, rounds: Int = ROUNDS): ByteArray {
        val rnd = SecureRandom()
        val salt = ByteArray(SALT).also(rnd::nextBytes)
        val iv = ByteArray(IV).also(rnd::nextBytes)
        val header = ByteBuffer.allocate(MAGIC.size + 4 + SALT).put(MAGIC).putInt(rounds).put(salt).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, rounds), GCMParameterSpec(128, iv))
        cipher.updateAAD(header)
        val body = cipher.doFinal(gzip(plain))
        return header + iv + body
    }

    /** Throws [BadFileException] for a file that isn't a Quiet SMS backup, or a wrong password / damaged file. */
    fun decrypt(data: ByteArray, password: CharArray): ByteArray {
        val headerLen = MAGIC.size + 4 + SALT
        if (data.size < headerLen + IV + 16 || !data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw BadFileException("Not a Quiet SMS encrypted backup")
        }
        val buf = ByteBuffer.wrap(data)
        buf.position(MAGIC.size)
        val rounds = buf.int
        if (rounds !in MIN_ROUNDS..MAX_ROUNDS) throw BadFileException("Not a Quiet SMS encrypted backup")
        val salt = ByteArray(SALT).also { buf.get(it) }
        val iv = ByteArray(IV).also { buf.get(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt, rounds), GCMParameterSpec(128, iv))
        cipher.updateAAD(data, 0, headerLen)
        val plain = try {
            cipher.doFinal(data, headerLen + IV, data.size - headerLen - IV)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw BadFileException("Wrong password, or the file is damaged")
        }
        return gunzip(plain)
    }

    private fun key(password: CharArray, salt: ByteArray, rounds: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, rounds, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES").also { bytes.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }

    private fun gzip(b: ByteArray): ByteArray =
        ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    // Capped so a crafted file can't expand into gigabytes.
    private fun gunzip(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(b)).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > 200 * 1024 * 1024) throw BadFileException("Backup is too large")
            }
        }
        return out.toByteArray()
    }
}
