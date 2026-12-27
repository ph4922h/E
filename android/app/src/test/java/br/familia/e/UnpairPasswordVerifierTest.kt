package br.familia.e

import br.familia.e.data.UnpairPasswordVerifier
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnpairPasswordVerifierTest {

    @Test
    fun verifyWithParams_acceptsExactMatchAndRejectsWrongOrTrimmed() {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val secret = "synthetic-test-secret-!42"
        val iterations = 10_000
        val expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(secret.toCharArray(), salt, iterations, 256))
            .encoded

        assertTrue(UnpairPasswordVerifier.verifyWithParams(secret, salt, expected, iterations))
        assertFalse(UnpairPasswordVerifier.verifyWithParams("wrong-password", salt, expected, iterations))
        assertFalse(UnpairPasswordVerifier.verifyWithParams("", salt, expected, iterations))
        assertFalse(UnpairPasswordVerifier.verifyWithParams(" $secret ", salt, expected, iterations))
        assertFalse(UnpairPasswordVerifier.verifyWithParams(secret.uppercase(), salt, expected, iterations))
    }

    @Test
    fun verify_rejectsEmptyAndOldHardcodedPassword() {
        assertFalse(UnpairPasswordVerifier.verify(""))
        assertFalse(UnpairPasswordVerifier.verify("familia123"))
        assertFalse(UnpairPasswordVerifier.verify("123456"))
    }
}
