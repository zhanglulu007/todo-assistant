package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.AEADBadTagException

class SyncCryptoVectorTest {

    @Serializable
    private data class CryptoVectorsFile(
        val version: Int,
        val keyDerivationCases: List<KeyDerivationCase>,
        val signingCases: List<SigningCase>,
        val encryptionCases: List<EncryptionCase>,
        val pairingUriCases: List<PairingUriCase>,
    )

    @Serializable
    private data class KeyDerivationCase(
        val name: String,
        val sharedSecretBase64Url: String,
        val expectedHmacKeyHex: String,
        val expectedEncKeyHex: String,
    )

    @Serializable
    private data class SigningCase(
        val name: String,
        val sharedSecretBase64Url: String,
        val method: String,
        val pathAndQuery: String,
        val deviceId: String,
        val timestampMs: Long,
        val bodyUtf8: String,
        val expectedBodySha256Hex: String,
        val expectedCanonicalString: String,
        val expectedSignatureHex: String,
    )

    @Serializable
    private data class EncryptionCase(
        val name: String,
        val sharedSecretBase64Url: String,
        val nonceBase64: String,
        val deviceId: String,
        val timestampMs: Long,
        val expectedAad: String,
        val plaintextUtf8: String,
        val expectedCiphertextBase64: String,
    )

    @Serializable
    private data class PairingUriCase(
        val name: String,
        val uri: String,
        val expectedVersion: Int,
        val expectedServerDeviceId: String,
        val expectedServerDeviceName: String,
        val expectedHosts: List<String>,
        val expectedPort: Int,
        val expectedSecretBase64Url: String,
        val expectedToken: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun loadVectors(): CryptoVectorsFile {
        val file = HlcVectorTest.resolveSpecFile("vectors/sync_crypto_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    @Test
    fun keyDerivationGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.keyDerivationCases.isNotEmpty())
        for (case in vectors.keyDerivationCases) {
            val secret = SyncCrypto.decodeBase64Url(case.sharedSecretBase64Url)
            assertEquals("secretSize ${case.name}", 32, secret.size)
            assertEquals("roundTripB64Url ${case.name}", case.sharedSecretBase64Url, SyncCrypto.encodeBase64Url(secret))

            val keys = SyncCrypto.deriveKeys(secret)
            assertEquals("hmacKey ${case.name}", case.expectedHmacKeyHex, SyncCrypto.toLowerHex(keys.hmacKey))
            assertEquals("encKey ${case.name}", case.expectedEncKeyHex, SyncCrypto.toLowerHex(keys.encKey))
        }
    }

    @Test
    fun signingAndVerificationGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.signingCases.isNotEmpty())
        for (case in vectors.signingCases) {
            val secret = SyncCrypto.decodeBase64Url(case.sharedSecretBase64Url)
            val keys = SyncCrypto.deriveKeys(secret)
            val bodyBytes = case.bodyUtf8.toByteArray(Charsets.UTF_8)

            val bodySha = SyncCrypto.sha256Hex(bodyBytes)
            assertEquals("bodySha ${case.name}", case.expectedBodySha256Hex, bodySha)

            val canonical = SyncCrypto.buildCanonicalString(
                method = case.method,
                pathAndQuery = case.pathAndQuery,
                deviceId = case.deviceId,
                timestampMs = case.timestampMs,
                bodySha256Hex = bodySha,
            )
            assertEquals("canonical ${case.name}", case.expectedCanonicalString, canonical)

            val sig = SyncCrypto.sign(
                hmacKey = keys.hmacKey,
                method = case.method,
                pathAndQuery = case.pathAndQuery,
                deviceId = case.deviceId,
                timestampMs = case.timestampMs,
                bodyBytes = bodyBytes,
            )
            assertEquals("signature ${case.name}", case.expectedSignatureHex, sig)

            assertTrue(
                "verify valid ${case.name}",
                SyncCrypto.verifySignature(
                    hmacKey = keys.hmacKey,
                    method = case.method,
                    pathAndQuery = case.pathAndQuery,
                    deviceId = case.deviceId,
                    timestampMs = case.timestampMs,
                    bodyBytes = bodyBytes,
                    signatureHex = sig,
                ),
            )

            // Negative checks: altered signature, altered body, altered timestamp
            val tamperedSig = (if (sig.startsWith("0")) "1" else "0") + sig.substring(1)
            assertFalse(
                "reject tampered sig ${case.name}",
                SyncCrypto.verifySignature(
                    hmacKey = keys.hmacKey,
                    method = case.method,
                    pathAndQuery = case.pathAndQuery,
                    deviceId = case.deviceId,
                    timestampMs = case.timestampMs,
                    bodyBytes = bodyBytes,
                    signatureHex = tamperedSig,
                ),
            )
            assertFalse(
                "reject tampered ts ${case.name}",
                SyncCrypto.verifySignature(
                    hmacKey = keys.hmacKey,
                    method = case.method,
                    pathAndQuery = case.pathAndQuery,
                    deviceId = case.deviceId,
                    timestampMs = case.timestampMs + 1L,
                    bodyBytes = bodyBytes,
                    signatureHex = sig,
                ),
            )
            assertFalse(
                "reject tampered body ${case.name}",
                SyncCrypto.verifySignature(
                    hmacKey = keys.hmacKey,
                    method = case.method,
                    pathAndQuery = case.pathAndQuery,
                    deviceId = case.deviceId,
                    timestampMs = case.timestampMs,
                    bodyBytes = bodyBytes + byteArrayOf(0x20),
                    signatureHex = sig,
                ),
            )
        }
    }

    @Test
    fun aesGcmEncryptionGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.encryptionCases.isNotEmpty())
        for (case in vectors.encryptionCases) {
            val secret = SyncCrypto.decodeBase64Url(case.sharedSecretBase64Url)
            val keys = SyncCrypto.deriveKeys(secret)
            val nonce = SyncCrypto.decodeBase64(case.nonceBase64)
            val plaintext = case.plaintextUtf8.toByteArray(Charsets.UTF_8)

            assertEquals("aad ${case.name}", case.expectedAad, SyncCrypto.buildAadString(case.deviceId, case.timestampMs))

            val envelope = SyncCrypto.encryptEnvelope(
                encKey = keys.encKey,
                deviceId = case.deviceId,
                timestampMs = case.timestampMs,
                plaintext = plaintext,
                explicitNonce = nonce,
            )
            assertEquals("v ${case.name}", 1, envelope.v)
            assertEquals("nonce ${case.name}", case.nonceBase64, envelope.nonce)
            assertEquals("ciphertext ${case.name}", case.expectedCiphertextBase64, envelope.ciphertext)

            val decrypted = SyncCrypto.decryptEnvelope(
                encKey = keys.encKey,
                deviceId = case.deviceId,
                timestampMs = case.timestampMs,
                envelope = envelope,
            )
            assertArrayEquals("plaintext ${case.name}", plaintext, decrypted)
        }
    }

    @Test
    fun aesGcmTamperingIsRejected() {
        val secret = ByteArray(32) { it.toByte() }
        val keys = SyncCrypto.deriveKeys(secret)
        val deviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199"
        val ts = 1764316800000L
        val plaintext = """{"hello":"待办助手"}""".toByteArray(Charsets.UTF_8)

        val envelope = SyncCrypto.encryptEnvelope(keys.encKey, deviceId, ts, plaintext)

        // 1. Tampered ciphertext bit
        val ctBytes = SyncCrypto.decodeBase64(envelope.ciphertext)
        ctBytes[0] = (ctBytes[0].toInt() xor 0x01).toByte()
        val tamperedCt = envelope.copy(ciphertext = SyncCrypto.encodeBase64(ctBytes))
        assertThrowsAead { SyncCrypto.decryptEnvelope(keys.encKey, deviceId, ts, tamperedCt) }

        // 2. Tampered AAD (deviceId)
        assertThrowsAead {
            SyncCrypto.decryptEnvelope(keys.encKey, "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192", ts, envelope)
        }

        // 3. Tampered AAD (timestampMs)
        assertThrowsAead {
            SyncCrypto.decryptEnvelope(keys.encKey, deviceId, ts + 1L, envelope)
        }

        // 4. Tampered nonce
        val nonceBytes = SyncCrypto.decodeBase64(envelope.nonce)
        nonceBytes[0] = (nonceBytes[0].toInt() xor 0x80).toByte()
        val tamperedNonce = envelope.copy(nonce = SyncCrypto.encodeBase64(nonceBytes))
        assertThrowsAead { SyncCrypto.decryptEnvelope(keys.encKey, deviceId, ts, tamperedNonce) }

        // 5. Wrong key
        val wrongKey = ByteArray(32) { (it + 1).toByte() }
        assertThrowsAead { SyncCrypto.decryptEnvelope(wrongKey, deviceId, ts, envelope) }
    }

    @Test
    fun pairingUriGoldenVectorsAndValidation() {
        val vectors = loadVectors()
        assertTrue(vectors.pairingUriCases.isNotEmpty())
        for (case in vectors.pairingUriCases) {
            val parsed = PairingUri.parse(case.uri)
            assertEquals("version ${case.name}", case.expectedVersion, parsed.version)
            assertEquals("id ${case.name}", case.expectedServerDeviceId, parsed.serverDeviceId)
            assertEquals("name ${case.name}", case.expectedServerDeviceName, parsed.serverDeviceName)
            assertEquals("hosts ${case.name}", case.expectedHosts, parsed.hosts)
            assertEquals("port ${case.name}", case.expectedPort, parsed.port)
            assertEquals("secret ${case.name}", case.expectedSecretBase64Url, parsed.secretBase64Url)
            assertEquals("token ${case.name}", case.expectedToken, parsed.token)

            assertEquals("canonicalFormat ${case.name}", case.uri, parsed.format())

            // Spec §3.1: '+' in name is also accepted on decode.
            val plusVariant = case.uri.replace("%20", "+")
            assertEquals("plusDecode ${case.name}", case.expectedServerDeviceName, PairingUri.parse(plusVariant).serverDeviceName)
        }

        // Invalid pairing URIs must be rejected
        assertThrowsIllegalArg { PairingUri.parse("https://example.com/pair") }
        assertThrowsIllegalArg { PairingUri.parse("todoassist://pair?v=2&id=a&name=b&hosts=1.2.3.4&port=52817&secret=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&token=abc") }
        assertThrowsIllegalArg { PairingUri.parse("todoassist://pair?v=1&id=a&name=b&hosts=1.2.3.4&port=52817&secret=short&token=abc") }
        assertThrowsIllegalArg { PairingUri.parse("todoassist://pair?v=1&id=a&name=b&hosts=&port=52817&secret=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&token=abc") }
    }

    private fun assertThrowsAead(block: () -> Unit) {
        try {
            block()
            fail("Expected AEADBadTagException")
        } catch (_: AEADBadTagException) {
            // expected
        }
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
