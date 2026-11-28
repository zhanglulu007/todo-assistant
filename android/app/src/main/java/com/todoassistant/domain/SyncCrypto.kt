package com.todoassistant.domain

import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class DerivedKeys(
    val hmacKey: ByteArray,
    val encKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DerivedKeys) return false
        return hmacKey.contentEquals(other.hmacKey) && encKey.contentEquals(other.encKey)
    }

    override fun hashCode(): Int {
        var result = hmacKey.contentHashCode()
        result = 31 * result + encKey.contentHashCode()
        return result
    }
}

/**
 * Pure JVM implementation of `spec/protocol.md` §3 security primitives:
 * - Key derivation (HMAC-SHA256 with fixed domain labels)
 * - Request & response signing (Encrypt-then-MAC over raw UTF-8 body bytes)
 * - AES-256-GCM payload encryption with AAD = "{deviceId}|{timestampMs}"
 * - Pairing URI (`todoassist://pair?...`) parsing & canonical formatting
 */
object SyncCrypto {

    const val PROTOCOL_VERSION = 1
    const val SHARED_SECRET_BYTES = 32
    const val GCM_NONCE_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val REPLAY_WINDOW_MS = 300_000L

    private val HMAC_LABEL = "todoassistant-v1-hmac".toByteArray(Charsets.UTF_8)
    private val ENC_LABEL = "todoassistant-v1-enc".toByteArray(Charsets.UTF_8)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val secureRandom = SecureRandom()

    fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decodeBase64Url(encoded: String): ByteArray {
        require(encoded.isNotBlank()) { "Base64URL input must not be blank" }
        return Base64.getUrlDecoder().decode(encoded.trim())
    }

    fun encodeBase64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(encoded: String): ByteArray {
        require(encoded.isNotBlank()) { "Base64 input must not be blank" }
        return Base64.getDecoder().decode(encoded.trim())
    }

    fun toLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return toLowerHex(digest)
    }

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun deriveKeys(sharedSecret: ByteArray): DerivedKeys {
        require(sharedSecret.size == SHARED_SECRET_BYTES) {
            "sharedSecret must be $SHARED_SECRET_BYTES bytes, got ${sharedSecret.size}"
        }
        val hmacKey = hmacSha256(sharedSecret, HMAC_LABEL)
        val encKey = hmacSha256(sharedSecret, ENC_LABEL)
        return DerivedKeys(hmacKey = hmacKey, encKey = encKey)
    }

    fun buildCanonicalString(
        method: String,
        pathAndQuery: String,
        deviceId: String,
        timestampMs: Long,
        bodySha256Hex: String,
    ): String = "${method.uppercase(Locale.US)}\n$pathAndQuery\n$deviceId\n$timestampMs\n$bodySha256Hex"

    fun sign(
        hmacKey: ByteArray,
        method: String,
        pathAndQuery: String,
        deviceId: String,
        timestampMs: Long,
        bodyBytes: ByteArray,
    ): String {
        val bodyHash = sha256Hex(bodyBytes)
        val canonical = buildCanonicalString(
            method = method,
            pathAndQuery = pathAndQuery,
            deviceId = deviceId,
            timestampMs = timestampMs,
            bodySha256Hex = bodyHash,
        )
        val macBytes = hmacSha256(hmacKey, canonical.toByteArray(Charsets.UTF_8))
        return toLowerHex(macBytes)
    }

    fun verifySignature(
        hmacKey: ByteArray,
        method: String,
        pathAndQuery: String,
        deviceId: String,
        timestampMs: Long,
        bodyBytes: ByteArray,
        signatureHex: String,
    ): Boolean {
        if (signatureHex.length != 64) return false
        val expected = sign(
            hmacKey = hmacKey,
            method = method,
            pathAndQuery = pathAndQuery,
            deviceId = deviceId,
            timestampMs = timestampMs,
            bodyBytes = bodyBytes,
        )
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.US_ASCII),
            signatureHex.toByteArray(Charsets.US_ASCII),
        )
    }

    fun buildAadString(deviceId: String, timestampMs: Long): String = "$deviceId|$timestampMs"

    fun buildAadBytes(deviceId: String, timestampMs: Long): ByteArray =
        buildAadString(deviceId, timestampMs).toByteArray(Charsets.UTF_8)

    fun encryptEnvelope(
        encKey: ByteArray,
        deviceId: String,
        timestampMs: Long,
        plaintext: ByteArray,
        explicitNonce: ByteArray? = null,
    ): EncryptedEnvelope {
        require(encKey.size == SHARED_SECRET_BYTES) {
            "encKey must be $SHARED_SECRET_BYTES bytes, got ${encKey.size}"
        }
        val nonce = if (explicitNonce != null) {
            require(explicitNonce.size == GCM_NONCE_BYTES) {
                "nonce must be $GCM_NONCE_BYTES bytes, got ${explicitNonce.size}"
            }
            explicitNonce
        } else {
            ByteArray(GCM_NONCE_BYTES).also { secureRandom.nextBytes(it) }
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(encKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        cipher.updateAAD(buildAadBytes(deviceId, timestampMs))
        val ciphertextWithTag = cipher.doFinal(plaintext)

        return EncryptedEnvelope(
            v = PROTOCOL_VERSION,
            nonce = encodeBase64(nonce),
            ciphertext = encodeBase64(ciphertextWithTag),
        )
    }

    fun decryptEnvelope(
        encKey: ByteArray,
        deviceId: String,
        timestampMs: Long,
        envelope: EncryptedEnvelope,
    ): ByteArray {
        require(encKey.size == SHARED_SECRET_BYTES) {
            "encKey must be $SHARED_SECRET_BYTES bytes, got ${encKey.size}"
        }
        require(envelope.v == PROTOCOL_VERSION) {
            "Unsupported envelope version: ${envelope.v}"
        }
        val nonce = decodeBase64(envelope.nonce)
        require(nonce.size == GCM_NONCE_BYTES) {
            "Invalid GCM nonce length: ${nonce.size}"
        }
        val ciphertextWithTag = decodeBase64(envelope.ciphertext)
        require(ciphertextWithTag.size >= GCM_TAG_BYTES) {
            "Ciphertext too short: ${ciphertextWithTag.size}"
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(encKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        cipher.updateAAD(buildAadBytes(deviceId, timestampMs))
        return cipher.doFinal(ciphertextWithTag)
    }

    /**
     * Strict RFC 3986 percent-encoding (spaces encoded as `%20`, unreserved chars untouched).
     */
    fun percentEncodeRfc3986(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val code = b.toInt() and 0xFF
            val isUnreserved = (code in 'A'.code..'Z'.code) ||
                (code in 'a'.code..'z'.code) ||
                (code in '0'.code..'9'.code) ||
                code == '-'.code ||
                code == '_'.code ||
                code == '.'.code ||
                code == '~'.code
            if (isUnreserved) {
                sb.append(code.toChar())
            } else {
                sb.append('%')
                sb.append(UPPER_HEX_CHARS[code ushr 4])
                sb.append(UPPER_HEX_CHARS[code and 0x0F])
            }
        }
        return sb.toString()
    }

    private val UPPER_HEX_CHARS = "0123456789ABCDEF".toCharArray()
}

data class PairingUri(
    val version: Int = SyncCrypto.PROTOCOL_VERSION,
    val serverDeviceId: String,
    val serverDeviceName: String,
    val hosts: List<String>,
    val port: Int,
    val secretBase64Url: String,
    val token: String,
) {
    init {
        require(version == SyncCrypto.PROTOCOL_VERSION) { "Unsupported pairing URI version: $version" }
        require(serverDeviceId.isNotBlank()) { "serverDeviceId must not be blank" }
        require(hosts.isNotEmpty() && hosts.all { it.isNotBlank() }) { "hosts must not be empty" }
        require(port in 1..65535) { "Invalid port: $port" }
        val decodedSecret = SyncCrypto.decodeBase64Url(secretBase64Url)
        require(decodedSecret.size == SyncCrypto.SHARED_SECRET_BYTES) {
            "Pairing secret must decode to 32 bytes, got ${decodedSecret.size}"
        }
        require(token.isNotBlank()) { "Pairing token must not be blank" }
    }

    fun secretBytes(): ByteArray = SyncCrypto.decodeBase64Url(secretBase64Url)

    fun format(): String = buildString {
        append(PREFIX)
        append("v=").append(version)
        append("&id=").append(SyncCrypto.percentEncodeRfc3986(serverDeviceId))
        append("&name=").append(SyncCrypto.percentEncodeRfc3986(serverDeviceName))
        append("&hosts=").append(hosts.joinToString(","))
        append("&port=").append(port)
        append("&secret=").append(secretBase64Url)
        append("&token=").append(SyncCrypto.percentEncodeRfc3986(token))
    }

    companion object {
        const val PREFIX = "todoassist://pair?"

        fun parse(raw: String): PairingUri {
            val trimmed = raw.trim()
            require(trimmed.startsWith(PREFIX, ignoreCase = true)) {
                "无效的配对码格式（必须以 $PREFIX 开头）"
            }
            val query = trimmed.substring(PREFIX.length)
            require(query.isNotBlank()) { "配对码缺少参数" }

            val params = LinkedHashMap<String, String>()
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val eqIdx = part.indexOf('=')
                if (eqIdx <= 0) continue
                val key = part.substring(0, eqIdx)
                val value = part.substring(eqIdx + 1)
                params[key] = value
            }

            val version = params["v"]?.toIntOrNull()
                ?: throw IllegalArgumentException("配对码缺少有效的版本号 v")
            require(version == SyncCrypto.PROTOCOL_VERSION) {
                "不支持的配对协议版本: $version"
            }

            val id = params["id"]?.let { URLDecoder.decode(it, Charsets.UTF_8) }?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("配对码缺少电脑设备 ID")

            val name = params["name"]?.let { URLDecoder.decode(it, Charsets.UTF_8) }?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: id

            val hostsRaw = params["hosts"]?.let { URLDecoder.decode(it, Charsets.UTF_8) }.orEmpty()
            val hosts = hostsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            require(hosts.isNotEmpty()) { "配对码缺少可用局域网地址" }

            val port = params["port"]?.toIntOrNull()
                ?: throw IllegalArgumentException("配对码缺少有效端口号")
            require(port in 1..65535) { "无效的端口号: $port" }

            val secret = params["secret"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("配对码缺少共享密钥")

            val token = params["token"]?.let { URLDecoder.decode(it, Charsets.UTF_8) }?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("配对码缺少一次性配对令牌")

            return PairingUri(
                version = version,
                serverDeviceId = id,
                serverDeviceName = name,
                hosts = hosts,
                port = port,
                secretBase64Url = secret,
                token = token,
            )
        }
    }
}
