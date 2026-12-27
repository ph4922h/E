package br.familia.e.data

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Valida a senha de desvinculação usando hash PBKDF2WithHmacSHA256 com salt aleatório
 * e comparação em tempo constante. A senha original nunca é armazenada no código-fonte.
 */
object UnpairPasswordVerifier {
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 120000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BASE64 = "Hn2CBPaLuA0PgC7CiF/lMw=="
    private const val HASH_BASE64 = "x5kfqNWQBlVvJcf86BYp1awyTyPQ9YaW/vsappLPuus="

    fun verify(input: String): Boolean {
        if (input.isEmpty()) return false
        val salt = Base64.getDecoder().decode(SALT_BASE64)
        val expectedHash = Base64.getDecoder().decode(HASH_BASE64)
        return verifyWithParams(
            input = input,
            saltBytes = salt,
            expectedHash = expectedHash,
            iterations = ITERATIONS
        )
    }

    internal fun verifyWithParams(
        input: String,
        saltBytes: ByteArray,
        expectedHash: ByteArray,
        iterations: Int = ITERATIONS
    ): Boolean {
        if (input.isEmpty() || saltBytes.isEmpty() || expectedHash.isEmpty() || iterations <= 0) {
            return false
        }
        val chars = input.toCharArray()
        return try {
            val spec = PBEKeySpec(chars, saltBytes, iterations, expectedHash.size * 8)
            val derived = SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
            MessageDigest.isEqual(derived, expectedHash)
        } catch (_: Exception) {
            false
        } finally {
            chars.fill('\u0000')
        }
    }
}
