package app.strata.sync.crypto

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// Crypto used by Firefox Sync / Mozilla accounts. javax.crypto / java.security only, with algorithm names that
// exist on the JVM and on Android (Conscrypt / BouncyCastle). Spec: docs/zen-sync-protocol.md §2-§6, Appendix A.

/** Base64 flavours used by the protocol. Both decoders accept padded and unpadded input. */
object B64 {
    fun urlDecode(s: String): ByteArray = java.util.Base64.getUrlDecoder().decode(s.trim())
    fun urlEncode(b: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun decode(s: String): ByteArray = java.util.Base64.getDecoder().decode(s.trim())
    fun encode(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)
}

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/** Lowercase hex. */
fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xff
        out[2 * i] = HEX_DIGITS[v ushr 4]
        out[2 * i + 1] = HEX_DIGITS[v and 0x0f]
    }
    return String(out)
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd-length hex" }
    return ByteArray(length / 2) { i ->
        val hi = Character.digit(this[2 * i], 16)
        val lo = Character.digit(this[2 * i + 1], 16)
        require(hi >= 0 && lo >= 0) { "invalid hex" }
        ((hi shl 4) or lo).toByte()
    }
}

object Crypto {
    val random: SecureRandom by lazy { SecureRandom() }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }

    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            // SecretKeySpec rejects empty keys; HMAC zero-pads keys anyway, so 32 zero bytes is equivalent.
            init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256"))
            parts.forEach { update(it) }
            doFinal()
        }

    /** RFC 5869 HKDF-SHA256. A null/empty salt means 32 zero bytes. */
    fun hkdf(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32))
        val prk = hmacSha256(if (salt == null || salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            t = hmacSha256(prk, t, info, byteArrayOf(counter++.toByte()))
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
        }
        return out
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun randomBase64Url(bytes: Int): String = B64.urlEncode(randomBytes(bytes))

    internal fun aesGcm(mode: Int, key: ByteArray, nonce: ByteArray, input: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(input)
    }
}

/** NIST P-256 helpers ("EC" + secp256r1, "ECDH"). */
object P256 {
    val params: ECParameterSpec by lazy { (generateKeyPair().public as ECPublicKey).params }

    fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), Crypto.random) }
            .generateKeyPair()

    fun publicKeyFromXY(x: ByteArray, y: ByteArray): PublicKey {
        require(x.size == 32 && y.size == 32) { "P-256 coordinates must be 32 bytes" }
        return KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, x), BigInteger(1, y)), params))
    }

    fun publicKeyFromUncompressed(p: ByteArray): PublicKey {
        require(p.size == 65 && p[0] == 4.toByte()) { "expected 65-byte uncompressed P-256 point" }
        return publicKeyFromXY(p.copyOfRange(1, 33), p.copyOfRange(33, 65))
    }

    fun privateKeyFromPkcs8(der: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))

    fun privateKeyFromScalar(d: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, d), params))

    fun x(pub: PublicKey): ByteArray = (pub as ECPublicKey).w.affineX.to32()
    fun y(pub: PublicKey): ByteArray = (pub as ECPublicKey).w.affineY.to32()

    /** 65-byte `04 || X || Y`. */
    fun uncompressed(pub: PublicKey): ByteArray = byteArrayOf(4) + x(pub) + y(pub)

    /** Raw ECDH shared secret (32-byte X coordinate). */
    fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }

    /** Compact JWK JSON in the exact key order AS serializes (§1.3). */
    fun jwkJson(pub: PublicKey): String =
        """{"kty":"EC","crv":"P-256","x":"${B64.urlEncode(x(pub))}","y":"${B64.urlEncode(y(pub))}"}"""

    /** `keys_jwk` authorization parameter: base64url_nopad(UTF-8(JWK JSON)). */
    fun keysJwk(pub: PublicKey): String = B64.urlEncode(jwkJson(pub).toByteArray(Charsets.UTF_8))

    private fun BigInteger.to32(): ByteArray {
        val b = toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }
}

/** PKCE (RFC 7636, S256). */
object Pkce {
    /** base64url_nopad(43 random bytes) = 58 chars, like AS. */
    fun newVerifier(): String = Crypto.randomBase64Url(43)
    fun challenge(verifier: String): String = B64.urlEncode(Crypto.sha256(verifier.toByteArray(Charsets.US_ASCII)))
}

private val jweJson = Json { ignoreUnknownKeys = true }

/** Compact JWE with alg=ECDH-ES (direct key agreement) and enc=A256GCM, as used for FxA `keys_jwe` (§2.4). */
object Jwe {
    fun decrypt(jwe: String, privateKey: PrivateKey): String {
        val seg = jwe.trim().split('.')
        require(seg.size == 5) { "JWE must have 5 segments" }
        require(seg[1].isEmpty()) { "JWE encrypted key must be empty for ECDH-ES" }
        val hdr = jweJson.parseToJsonElement(String(B64.urlDecode(seg[0]), Charsets.UTF_8)).jsonObject
        val alg = hdr["alg"]?.jsonPrimitive?.content
        val enc = hdr["enc"]?.jsonPrimitive?.content
        require(alg == "ECDH-ES" && enc == "A256GCM") { "unsupported JWE alg/enc: $alg/$enc" }
        val epk = hdr["epk"]?.jsonObject ?: throw IllegalArgumentException("JWE header has no epk")
        require(epk["kty"]?.jsonPrimitive?.content == "EC" && epk["crv"]?.jsonPrimitive?.content == "P-256") {
            "unsupported epk"
        }
        val peer = P256.publicKeyFromXY(
            B64.urlDecode(epk["x"]!!.jsonPrimitive.content),
            B64.urlDecode(epk["y"]!!.jsonPrimitive.content),
        )
        val z = P256.ecdh(privateKey, peer)
        val cek = concatKdf(z, enc)
        val ct = B64.urlDecode(seg[3]) + B64.urlDecode(seg[4])
        val pt = Crypto.aesGcm(Cipher.DECRYPT_MODE, cek, B64.urlDecode(seg[2]), ct, seg[0].toByteArray(Charsets.US_ASCII))
        return String(pt, Charsets.UTF_8)
    }

    /** Encrypts for [recipient]; the mirror of [decrypt] (used by tests and fixtures). */
    fun encrypt(plaintext: String, recipient: PublicKey, kid: String? = null): String {
        val eph = P256.generateKeyPair()
        val header = buildJsonObject {
            put("alg", "ECDH-ES")
            if (kid != null) put("kid", kid)
            put("epk", buildJsonObject {
                put("kty", "EC"); put("crv", "P-256")
                put("x", B64.urlEncode(P256.x(eph.public))); put("y", B64.urlEncode(P256.y(eph.public)))
            })
            put("enc", "A256GCM")
        }.toString()
        val h = B64.urlEncode(header.toByteArray(Charsets.UTF_8))
        val cek = concatKdf(P256.ecdh(eph.private, recipient), "A256GCM")
        val iv = Crypto.randomBytes(12)
        val out = Crypto.aesGcm(Cipher.ENCRYPT_MODE, cek, iv, plaintext.toByteArray(Charsets.UTF_8), h.toByteArray(Charsets.US_ASCII))
        val ct = out.copyOfRange(0, out.size - 16)
        val tag = out.copyOfRange(out.size - 16, out.size)
        return "$h..${B64.urlEncode(iv)}.${B64.urlEncode(ct)}.${B64.urlEncode(tag)}"
    }

    /** RFC 7518 §4.6 Concat KDF, single SHA-256 round, keydatalen 256, empty apu/apv. */
    fun concatKdf(z: ByteArray, algorithmId: String = "A256GCM"): ByteArray {
        val alg = algorithmId.toByteArray(Charsets.US_ASCII)
        val input = ByteBuffer.allocate(4 + z.size + 4 + alg.size + 4 + 4 + 4)
            .putInt(1).put(z).putInt(alg.size).put(alg).putInt(0).putInt(0).putInt(256).array()
        return Crypto.sha256(input)
    }
}

class HmacMismatchException(message: String = "HMAC mismatch") : GeneralSecurityException(message)

/** `{"ciphertext":..,"IV":..,"hmac":..}` (note uppercase IV). */
@Serializable
data class EncryptedPayload(
    @SerialName("IV") val iv: String,
    val hmac: String,
    val ciphertext: String,
) {
    fun toJson(): String = buildJsonObject {
        put("ciphertext", ciphertext); put("IV", iv); put("hmac", hmac)
    }.toString()

    companion object {
        fun fromJson(json: String): EncryptedPayload = fromJsonObject(jweJson.parseToJsonElement(json).jsonObject)
        fun fromJsonObject(o: JsonObject): EncryptedPayload = EncryptedPayload(
            iv = o["IV"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("payload has no IV"),
            hmac = o["hmac"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("payload has no hmac"),
            ciphertext = o["ciphertext"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("payload has no ciphertext"),
        )
    }
}

/** Sync key bundle: AES-256-CBC + HMAC-SHA256 over the base64 ciphertext string (§4.4). */
class KeyBundle(val encKey: ByteArray, val hmacKey: ByteArray) {
    init {
        require(encKey.size == 32 && hmacKey.size == 32) { "key bundle keys must be 32 bytes" }
    }

    fun encrypt(cleartext: String, iv: ByteArray = Crypto.randomBytes(16)): EncryptedPayload {
        require(iv.size == 16)
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
        val ctB64 = B64.encode(c.doFinal(cleartext.toByteArray(Charsets.UTF_8)))
        val hmac = Crypto.hmacSha256(hmacKey, ctB64.toByteArray(Charsets.US_ASCII)).toHex()
        return EncryptedPayload(iv = B64.encode(iv), hmac = hmac, ciphertext = ctB64)
    }

    /** Verifies the HMAC (constant time) before decrypting; throws [HmacMismatchException] on mismatch. */
    fun decrypt(payload: EncryptedPayload): String {
        val expected = Crypto.hmacSha256(hmacKey, payload.ciphertext.toByteArray(Charsets.US_ASCII))
        val given = try {
            payload.hmac.lowercase().hexToBytes()
        } catch (e: IllegalArgumentException) {
            throw HmacMismatchException("malformed hmac")
        }
        if (!Crypto.constantTimeEquals(expected, given)) throw HmacMismatchException()
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(B64.decode(payload.iv)))
        return String(c.doFinal(B64.decode(payload.ciphertext)), Charsets.UTF_8)
    }

    fun encryptToJson(cleartext: String): String = encrypt(cleartext).toJson()
    fun decryptJson(payloadJson: String): String = decrypt(EncryptedPayload.fromJson(payloadJson))

    companion object {
        /** kSync (64 bytes): encKey = [0:32], hmacKey = [32:64]. */
        fun fromKSync(kSync: ByteArray): KeyBundle {
            require(kSync.size == 64) { "kSync must be 64 bytes" }
            return KeyBundle(kSync.copyOfRange(0, 32), kSync.copyOfRange(32, 64))
        }

        fun fromBase64(enc: String, hmac: String): KeyBundle = KeyBundle(B64.decode(enc), B64.decode(hmac))
    }
}

/** RFC 8188 "aes128gcm" content coding keyed per RFC 8291 (Web Push); used for FxA device commands (§6.5). */
object Ece {
    const val DEFAULT_RS = 4096
    private const val TAG = 16

    data class Keys(val ikm: ByteArray, val cek: ByteArray, val nonce: ByteArray)

    /**
     * @param ecdhSecret ECDH between the receiver (user agent) and the sender (application server) keys.
     * @param uaPublic 65-byte receiver public key, [asPublic] 65-byte sender public key.
     */
    fun deriveKeys(ecdhSecret: ByteArray, authSecret: ByteArray, uaPublic: ByteArray, asPublic: ByteArray, salt: ByteArray): Keys {
        val info = "WebPush: info\u0000".toByteArray(Charsets.US_ASCII) + uaPublic + asPublic
        val ikm = Crypto.hkdf(ecdhSecret, authSecret, info, 32)
        val cek = Crypto.hkdf(ikm, salt, "Content-Encoding: aes128gcm\u0000".toByteArray(Charsets.US_ASCII), 16)
        val nonce = Crypto.hkdf(ikm, salt, "Content-Encoding: nonce\u0000".toByteArray(Charsets.US_ASCII), 12)
        return Keys(ikm, cek, nonce)
    }

    fun decrypt(body: ByteArray, privateKey: PrivateKey, ourPublic: ByteArray, authSecret: ByteArray): ByteArray {
        if (body.size < 21) throw GeneralSecurityException("aes128gcm body too short")
        val salt = body.copyOfRange(0, 16)
        val rs = ByteBuffer.wrap(body, 16, 4).int.toLong() and 0xffffffffL
        val idlen = body[20].toInt() and 0xff
        if (rs < 18 || idlen != 65 || body.size < 21 + idlen) throw GeneralSecurityException("bad aes128gcm header")
        val keyId = body.copyOfRange(21, 21 + idlen)
        val secret = P256.ecdh(privateKey, P256.publicKeyFromUncompressed(keyId))
        val keys = deriveKeys(secret, authSecret, ourPublic, keyId, salt)
        val out = ByteArrayOutputStream()
        var offset = 21 + idlen
        var seq = 0L
        if (offset >= body.size) throw GeneralSecurityException("aes128gcm body has no records")
        while (offset < body.size) {
            val end = minOf(offset.toLong() + rs, body.size.toLong()).toInt()
            val last = end == body.size
            val pt = Crypto.aesGcm(Cipher.DECRYPT_MODE, keys.cek, nonceFor(keys.nonce, seq), body.copyOfRange(offset, end))
            var i = pt.size - 1
            while (i >= 0 && pt[i] == 0.toByte()) i--
            if (i < 0) throw GeneralSecurityException("aes128gcm record has no delimiter")
            val delimiter = pt[i].toInt()
            if ((last && delimiter != 2) || (!last && delimiter != 1)) throw GeneralSecurityException("bad aes128gcm delimiter")
            out.write(pt, 0, i)
            offset = end
            seq++
        }
        return out.toByteArray()
    }

    fun encrypt(
        plaintext: ByteArray,
        receiverPublic: ByteArray,
        authSecret: ByteArray,
        salt: ByteArray = Crypto.randomBytes(16),
        ephemeral: KeyPair = P256.generateKeyPair(),
        rs: Int = DEFAULT_RS,
    ): ByteArray {
        require(rs >= 18 && salt.size == 16)
        val ephPub = P256.uncompressed(ephemeral.public)
        val secret = P256.ecdh(ephemeral.private, P256.publicKeyFromUncompressed(receiverPublic))
        val keys = deriveKeys(secret, authSecret, receiverPublic, ephPub, salt)
        val out = ByteArrayOutputStream()
        out.write(salt)
        out.write(ByteBuffer.allocate(4).putInt(rs).array())
        out.write(ephPub.size)
        out.write(ephPub)
        val chunk = rs - TAG - 1
        var pos = 0
        var seq = 0L
        do {
            val n = minOf(chunk, plaintext.size - pos)
            val last = pos + n >= plaintext.size
            val record = plaintext.copyOfRange(pos, pos + n) + byteArrayOf(if (last) 2 else 1)
            out.write(Crypto.aesGcm(Cipher.ENCRYPT_MODE, keys.cek, nonceFor(keys.nonce, seq), record))
            pos += n
            seq++
        } while (pos < plaintext.size)
        return out.toByteArray()
    }

    private fun nonceFor(base: ByteArray, seq: Long): ByteArray {
        val n = base.copyOf()
        for (i in 0 until 8) {
            n[n.size - 1 - i] = (n[n.size - 1 - i].toInt() xor ((seq ushr (8 * i)).toInt() and 0xff)).toByte()
        }
        return n
    }
}

/** Hawk request signing for Sync storage (§3.2). */
object Hawk {
    fun normalizedString(
        ts: Long, nonce: String, method: String, resource: String, host: String, port: Int,
        hash: String? = null, ext: String? = null,
    ): String {
        val escapedExt = ext?.replace("\\", "\\\\")?.replace("\n", "\\n") ?: ""
        return "hawk.1.header\n$ts\n$nonce\n${method.uppercase()}\n$resource\n${host.lowercase()}\n$port\n${hash ?: ""}\n$escapedExt\n"
    }

    fun mac(key: ByteArray, normalized: String): String =
        B64.encode(Crypto.hmacSha256(key, normalized.toByteArray(Charsets.UTF_8)))

    /** base64(SHA-256("hawk.1.payload\n" + contentType + "\n" + body + "\n")), content type without parameters. */
    fun payloadHash(contentType: String, body: ByteArray): String {
        val ct = contentType.substringBefore(';').trim().lowercase()
        return B64.encode(
            Crypto.sha256("hawk.1.payload\n$ct\n".toByteArray(Charsets.UTF_8), body, "\n".toByteArray(Charsets.UTF_8)),
        )
    }

    fun randomNonce(): String = B64.encode(Crypto.randomBytes(8))

    /** `Hawk id="..", ts="..", nonce="..", [hash="..", ]mac=".."`. The key is used as raw bytes. */
    fun header(
        id: String, key: ByteArray, method: String, resource: String, host: String, port: Int, ts: Long,
        nonce: String = randomNonce(), hash: String? = null,
    ): String {
        val mac = mac(key, normalizedString(ts, nonce, method, resource, host, port, hash))
        val sb = StringBuilder("Hawk id=\"").append(quote(id)).append("\", ts=\"").append(ts)
            .append("\", nonce=\"").append(quote(nonce)).append('"')
        if (hash != null) sb.append(", hash=\"").append(quote(hash)).append('"')
        sb.append(", mac=\"").append(quote(mac)).append('"')
        return sb.toString()
    }

    private fun quote(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
}

/** FxA key-derivation helpers. */
object FxaKeys {
    /** `Authorization` value for session-token bearer auth: `Bearer fxs_<hex(tokenId)>` (§2.3). */
    fun sessionTokenBearer(sessionTokenHex: String): String = "Bearer fxs_" + sessionTokenOkm(sessionTokenHex).copyOfRange(0, 32).toHex()

    fun sessionTokenOkm(sessionTokenHex: String): ByteArray =
        Crypto.hkdf(sessionTokenHex.hexToBytes(), null, "identity.mozilla.com/picl/v1/sessionToken".toByteArray(), 64)

    /** Desktop derivation of the oldsync scoped key from kB (§2.5, §8.2). Returns (k base64url, kid). */
    fun oldsyncKeyFromKb(kB: ByteArray, keyRotationTimestamp: Long): Pair<String, String> {
        val k = Crypto.hkdf(kB, null, "identity.mozilla.com/picl/v1/oldsync".toByteArray(), 64)
        val kid = "$keyRotationTimestamp-" + B64.urlEncode(Crypto.sha256(kB).copyOfRange(0, 16))
        return B64.urlEncode(k) to kid
    }

    /** X-Client-State / send-tab kid hex: lowercase hex of base64url-decode(kid after the first '-'). */
    fun kidHex(kid: String): String = B64.urlDecode(kid.substringAfter('-')).toHex()
}
