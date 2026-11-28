package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.Ece
import app.strata.sync.crypto.EncryptedPayload
import app.strata.sync.crypto.FxaKeys
import app.strata.sync.crypto.Hawk
import app.strata.sync.crypto.HmacMismatchException
import app.strata.sync.crypto.Jwe
import app.strata.sync.crypto.KeyBundle
import app.strata.sync.crypto.P256
import app.strata.sync.crypto.Pkce
import app.strata.sync.crypto.hexToBytes
import app.strata.sync.crypto.toHex
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Every test vector of docs/zen-sync-protocol.md §8. */
class CryptoVectorsTest {

    // ---- §8.1 keys_jwe

    private val jweD = "UayD4kn_4QHvLvLLSSaANfDUp9AcQndQu_TohQKoyn8"
    private val jweX = "ARvGIPJ5eIFdp6YTM-INVDqwfun2R9FfCUvXbH7QCIU"
    private val jweY = "hk8gP0Po8nBh-WSiTsvsyesC5c1L6fGOEVuX8FHsvTs"
    private val keysJwk =
        "eyJrdHkiOiJFQyIsImNydiI6IlAtMjU2IiwieCI6IkFSdkdJUEo1ZUlGZHA2WVRNLUlOVkRxd2Z1bjJSOUZmQ1V2WGJIN1FDSVUiLCJ5IjoiaGs4Z1AwUG84bkJoLVdTaVRzdnN5ZXNDNWMxTDZmR09FVnVYOEZIc3ZUcyJ9"
    private val jwe =
        "eyJhbGciOiJFQ0RILUVTIiwia2lkIjoiNFBKTTl5dGVGeUtsb21ILWd2UUtyWGZ0a0N3ak9HNHRfTmpYVXhLM1VqSSIsImVwayI6eyJrdHkiOiJFQyIsImNydiI6IlAtMjU2IiwieCI6IlB3eG9Na1RjSVZ2TFlKWU4wM2R0Y3o2TEJrR0FHaU1hZWlNQ3lTZXEzb2MiLCJ5IjoiLUYtTllRRDZwNUdSQ2ZoYm1hN3NvNkhxdExhVlNub012S0pFcjFBeWlaSSJ9LCJlbmMiOiJBMjU2R0NNIn0..b9FPhjjpmAmo_rP8.ur9jTry21Y2trvtcanSFmAtiRfF6s6qqyg6ruRal7PCwa7PxDzAuMN6DZW5BiK8UREOH08-FyRcIgdDOm5Zq8KwVAn56PGfcH30aNDGQNkA_mpfjx5Tj2z8kI6ryLWew4PGZb-PsL1g-_eyXhktq7dAhetjNYttKwSREWQFokv7N3nJGpukBqnwL1ost-MjDXlINZLVJKAiMHDcu-q7Epitwid2c2JVGOSCJjbZ4-zbxVmZ4o9xhFb2lbvdiaMygH6bPlrjEK99uT6XKtaIZmyDwftbD6G3x4On-CqA2TNL6ILRaJMtmyX--ctL0IrngUIHg_F0Wz94v.zBD8NACkUcZTPLH0tceGnA"

    @Test fun keysJwkMatchesVector() {
        val pub = P256.publicKeyFromXY(B64.urlDecode(jweX), B64.urlDecode(jweY))
        assertEquals(keysJwk, P256.keysJwk(pub))
        assertEquals(168, P256.keysJwk(pub).length)
    }

    @Test fun jweIntermediates() {
        val header = String(B64.urlDecode(jwe.substringBefore('.')))
        assertEquals(
            """{"alg":"ECDH-ES","kid":"4PJM9yteFyKlomH-gvQKrXftkCwjOG4t_NjXUxK3UjI","epk":{"kty":"EC","crv":"P-256","x":"PwxoMkTcIVvLYJYN03dtcz6LBkGAGiMaeiMCySeq3oc","y":"-F-NYQD6p5GRCfhbma7so6HqtLaVSnoMvKJEr1AyiZI"},"enc":"A256GCM"}""",
            header,
        )
        val priv = P256.privateKeyFromScalar(B64.urlDecode(jweD))
        val epk = P256.publicKeyFromXY(
            B64.urlDecode("PwxoMkTcIVvLYJYN03dtcz6LBkGAGiMaeiMCySeq3oc"),
            B64.urlDecode("-F-NYQD6p5GRCfhbma7so6HqtLaVSnoMvKJEr1AyiZI"),
        )
        val z = P256.ecdh(priv, epk)
        assertEquals("7e10e7c909290c47ef711ac1313959dfa2de401ddcd07f6e5476099797f7ad22", z.toHex())
        assertEquals("c9b92e59b1fa0124a299e2141d2b004ef77c79c35fd7dd84ef3d31cc71367d2c", Jwe.concatKdf(z).toHex())
    }

    @Test fun jweDecryptYieldsKSync() {
        val priv = P256.privateKeyFromScalar(B64.urlDecode(jweD))
        // Also exercise the PKCS#8 path the OAuth flow uses.
        val viaPkcs8 = P256.privateKeyFromPkcs8(priv.encoded)
        for (key in listOf(priv, viaPkcs8)) {
            val plaintext = Jwe.decrypt(jwe, key)
            val o = SyncJson.parseToJsonElement(plaintext).jsonObject[OLDSYNC_SCOPE]!!.jsonObject
            assertEquals("1526414944666-zgTjf5oXmPmBjxwXWFsDWg", o["kid"]!!.jsonPrimitive.content)
            val k = o["k"]!!.jsonPrimitive.content
            assertEquals("8ek1VNk4sjrNP0DhGC4crzQtwmpoR64zHuFMHb4Tw-exR70Z2SSIfMSrJDTLEZid9lD05-hbA3n2Q4Esjlu1tA", k)
            val bundle = KeyBundle.fromKSync(B64.urlDecode(k))
            assertEquals("8ek1VNk4sjrNP0DhGC4crzQtwmpoR64zHuFMHb4Tw+c=", B64.encode(bundle.encKey))
            assertEquals("sUe9GdkkiHzEqyQ0yxGYnfZQ9OfoWwN59kOBLI5btbQ=", B64.encode(bundle.hmacKey))
        }
    }

    @Test fun jweRoundTrip() {
        val kp = P256.generateKeyPair()
        val text = """{"hello":"wörld"}"""
        assertEquals(text, Jwe.decrypt(Jwe.encrypt(text, kp.public, kid = "x"), kp.private))
    }

    @Test fun jweRejectsTamperedHeader() {
        val priv = P256.privateKeyFromScalar(B64.urlDecode(jweD))
        val seg = jwe.split('.').toMutableList()
        val hdr = String(B64.urlDecode(seg[0])).replace("\"kid\":\"4", "\"kid\":\"5")
        seg[0] = B64.urlEncode(hdr.toByteArray())
        try {
            Jwe.decrypt(seg.joinToString("."), priv)
            fail("AAD change must fail GCM")
        } catch (e: Exception) {
            // expected
        }
    }

    // ---- §8.2 kB -> kSync, kid; HKDF

    @Test fun kbToKSyncAndKid() {
        val (k, kid) = FxaKeys.oldsyncKeyFromKb("eaf9570b7219a4187d3d6bf3cec2770c2e0719b7cc0dfbb38243d6f1881675e9".hexToBytes(), 1510726317123)
        assertEquals("DW_ll5GwX6SJ5GPqJVAuMUP2t6kDqhUulc2cbt26xbTcaKGQl-9l29FHAQ7kUiJETma4s9fIpEHrt909zgFang", k)
        assertEquals("1510726317123-IqQv4onc7VcVE1kTQkyyOw", kid)
        assertEquals("22a42fe289dced5715135913424cb23b", FxaKeys.kidHex(kid))
        assertEquals("22a42fe289dced5715135913424cb23b", ScopedKey(k, kid).kidHex)
    }

    @Test fun hkdfRfc5869Case1() {
        val okm = Crypto.hkdf(
            ByteArray(22) { 0x0b }, "000102030405060708090a0b0c".hexToBytes(), "f0f1f2f3f4f5f6f7f8f9".hexToBytes(), 42,
        )
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.toHex())
    }

    // ---- §8.3 / §8.4 Hawk

    @Test fun hawkMacVector() {
        val key = intArrayOf(11, 19, 228, 209, 79, 189, 200, 59, 166, 47, 86, 254, 235, 184, 120, 197, 75, 152, 201, 79, 115, 61,
            111, 242, 219, 187, 173, 14, 227, 108, 60, 232).map { it.toByte() }.toByteArray()
        val normalized = Hawk.normalizedString(1000, "nonny", "POST", "/v1/api", "mysite.com", 443)
        assertEquals("hawk.1.header\n1000\nnonny\nPOST\n/v1/api\nmysite.com\n443\n\n\n", normalized)
        val expected = intArrayOf(192, 227, 235, 121, 157, 185, 197, 79, 189, 214, 235, 139, 9, 232, 99, 55, 67, 30, 68, 0, 150, 187,
            192, 238, 21, 200, 209, 107, 245, 159, 243, 178).map { it.toByte() }.toByteArray()
        assertArrayEquals(expected, Crypto.hmacSha256(key, normalized.toByteArray()))
        assertEquals("wOPreZ25xU+91uuLCehjN0MeRACWu8DuFcjRa/Wf87I=", Hawk.mac(key, normalized))
        assertEquals(
            "Hawk id=\"abc\", ts=\"1000\", nonce=\"nonny\", mac=\"wOPreZ25xU+91uuLCehjN0MeRACWu8DuFcjRa/Wf87I=\"",
            Hawk.header("abc", key, "post", "/v1/api", "MySite.com", 443, 1000, "nonny"),
        )
    }

    @Test fun hawkPayloadHashVector() {
        val expected = intArrayOf(228, 238, 241, 224, 235, 114, 158, 112, 211, 254, 118, 89, 25, 236, 87, 176, 181, 54, 61, 135, 42,
            223, 188, 103, 194, 59, 83, 36, 136, 31, 198, 50).map { it.toByte() }.toByteArray()
        assertEquals(B64.encode(expected), Hawk.payloadHash("text/plain", "pàyload".toByteArray(Charsets.UTF_8)))
        assertEquals(B64.encode(expected), Hawk.payloadHash("text/plain; charset=utf-8", "pàyload".toByteArray(Charsets.UTF_8)))
        // With a hash the header carries it before mac and the normalized string includes it.
        val h = Hawk.header("id", "k".toByteArray(), "PUT", "/x", "h", 443, 1, "n", hash = B64.encode(expected))
        assertTrue(h.contains("hash=\"${B64.encode(expected)}\", mac=\""))
    }

    @Test fun hawkStorageRequestVector() {
        val key = "zGsNpvBeHr8n6Rj3Yt0Vw9Qk2LmAaXc4E5sDf6Gh7Jk=".toByteArray(Charsets.UTF_8)
        val normalized = Hawk.normalizedString(1764288000, "q1w2e3r4", "GET", "/1.5/12345678/info/collections",
            "sync-1-us-west1-g.sync.services.mozilla.com", 443)
        assertEquals(
            "hawk.1.header\n1764288000\nq1w2e3r4\nGET\n/1.5/12345678/info/collections\nsync-1-us-west1-g.sync.services.mozilla.com\n443\n\n\n",
            normalized,
        )
        assertEquals(
            "Hawk id=\"<token.id>\", ts=\"1764288000\", nonce=\"q1w2e3r4\", mac=\"030/FGx2rBWz1g8je95kLJTcLLcrDz1UyzHHw+6VdNI=\"",
            Hawk.header("<token.id>", key, "GET", "/1.5/12345678/info/collections", "sync-1-us-west1-g.sync.services.mozilla.com",
                443, 1764288000, "q1w2e3r4"),
        )
    }

    // ---- §8.5 BSO

    private val bsoEnc = "9K/wLdXdw+nrTtXo4ZpECyHFNr4d7aYHqeg3KW9+m6Q="
    private val bsoHmac = "MMntEfutgLTc8FlTLQFms8/xMPmCldqPlq/QQXEjx70="
    private val bsoIv = "GX8L37AAb2FZJMzIoXlX8w=="
    private val bsoCt =
        "NMsdnRulLwQsVcwxKW9XwaUe7ouJk5Wn80QhbD80l0HEcZGCynh45qIbeYBik0lgcHbKmlIxTJNwU+OeqipN+/j7MqhjKOGIlvbpiPQQLC6/ffF2vbzL0nzMUuSyvaQzyGGkSYM2xUFt06aNivoQTvU2GgGmUK6MvadoY38hhW2LCMkoZcNfgCqJ26lO1O0sEO6zHsk3IVz6vsKiJ2Hq6VCo7hu123wNegmujHWQSGyf8JeudZjKzfi0OFRRvvm4QAKyBWf0MgrW1F8SFDnVfkq8amCB7NhdwhgLWbN+21NitNwWYknoEWe1m6hmGZDgDT32uxzWxCV8QqqrpH/ZggViEr9uMgoy4lYaWqP7G5WKvvechc62aqnsNEYhH26A5QgzmlNyvB+KPFvPsYzxDnSCjOoRSLx7GG86wT59QZw="
    private val bsoMac = "b1e6c18ac30deb70236bc0d65a46f7a4dce3b8b0e02cf92182b914e3afa5eebc"
    private val bsoClear =
        """{"id":"5qRsgXWRJZXr","histUri":"file:///Users/jason/Library/Application%20Support/Firefox/Profiles/ksgd7wpk.LocalSyncServer/weave/logs/","title":"Index of file:///Users/jason/Library/Application Support/Firefox/Profiles/ksgd7wpk.LocalSyncServer/weave/logs/","visits":[{"date":1319149012372425,"type":1}]}"""

    @Test fun bsoDecryptVector() {
        val kb = KeyBundle.fromBase64(bsoEnc, bsoHmac)
        val payload = """{"ciphertext":"$bsoCt","IV":"$bsoIv","hmac":"$bsoMac"}"""
        assertEquals(bsoClear, kb.decryptJson(payload))
        val visit = Records.parseHistory("5qRsgXWRJZXr", SyncJson.parseToJsonElement(bsoClear).jsonObject)!!
        assertEquals(1319149012372L, visit.lastVisitMs)
    }

    @Test fun bsoEncryptVectorAndRoundTrip() {
        val kb = KeyBundle.fromBase64(bsoEnc, bsoHmac)
        val enc = kb.encrypt(bsoClear, B64.decode(bsoIv))
        assertEquals(bsoCt, enc.ciphertext)
        assertEquals(bsoMac, enc.hmac)
        assertEquals(bsoIv, enc.iv)
        val random = kb.encryptToJson("""{"id":"x","ü":1}""")
        assertTrue(random.contains("\"IV\""))
        assertEquals("""{"id":"x","ü":1}""", kb.decryptJson(random))
    }

    @Test fun bsoHmacMismatchIsRejected() {
        val kb = KeyBundle.fromBase64(bsoEnc, bsoHmac)
        val badMac = bsoMac.replaceRange(0, 1, "c")
        try {
            kb.decrypt(EncryptedPayload(bsoIv, badMac, bsoCt))
            fail("must not decrypt")
        } catch (e: HmacMismatchException) {
            // expected
        }
        val otherKey = KeyBundle(B64.decode(bsoEnc), ByteArray(32))
        try {
            otherKey.decrypt(EncryptedPayload(bsoIv, bsoMac, bsoCt))
            fail("must not decrypt")
        } catch (e: HmacMismatchException) {
            // expected
        }
    }

    // ---- §8.6 bearer

    @Test fun sessionTokenBearerVector() {
        val st = "0f".repeat(32)
        assertEquals("Bearer fxs_923ee512d6153af6796ecb3aaddb1e8a48a713ef79cf0dbcfcc124456fd3ed6a", FxaKeys.sessionTokenBearer(st))
        assertEquals("35456ac60b4940ad3190dbc15832e93c25ebf5182f916d3257cf3604c2999920",
            FxaKeys.sessionTokenOkm(st).copyOfRange(32, 64).toHex())
    }

    // ---- §8.7 RFC 8291

    private val uaPrivate = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"
    private val uaPublic = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    private val authSecret = "BTBZMqHH6r4Tts7J_aSIgg"
    private val pushBody =
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"

    @Test fun rfc8291Intermediates() {
        val body = B64.urlDecode(pushBody)
        val salt = body.copyOfRange(0, 16)
        assertEquals(4096, java.nio.ByteBuffer.wrap(body, 16, 4).int)
        assertEquals(65, body[20].toInt())
        val keyId = body.copyOfRange(21, 86)
        val priv = P256.privateKeyFromScalar(B64.urlDecode(uaPrivate))
        val ecdh = P256.ecdh(priv, P256.publicKeyFromUncompressed(keyId))
        assertEquals("kyrL1jIIOHEzg3sM2ZWRHDRB62YACZhhSlknJ672kSs", B64.urlEncode(ecdh))
        val keys = Ece.deriveKeys(ecdh, B64.urlDecode(authSecret), B64.urlDecode(uaPublic), keyId, salt)
        assertEquals("S4lYMb_L0FxCeq0WhDx813KgSYqU26kOyzWUdsXYyrg", B64.urlEncode(keys.ikm))
        assertEquals("oIhVW04MRdy2XN9CiKLxTg", B64.urlEncode(keys.cek))
        assertEquals("4h_95klXJ5E_qnoN", B64.urlEncode(keys.nonce))
    }

    @Test fun rfc8291Decrypt() {
        val priv = P256.privateKeyFromScalar(B64.urlDecode(uaPrivate))
        val pt = Ece.decrypt(B64.urlDecode(pushBody), priv, B64.urlDecode(uaPublic), B64.urlDecode(authSecret))
        assertEquals("When I grow up, I want to be a watermelon", String(pt))
    }

    @Test fun eceRoundTripSingleAndMultiRecord() {
        val kp = P256.generateKeyPair()
        val pub = P256.uncompressed(kp.public)
        val auth = Crypto.randomBytes(16)
        val small = """{"entries":[{"title":"t","url":"https://example.com/"}]}""".toByteArray()
        assertArrayEquals(small, Ece.decrypt(Ece.encrypt(small, pub, auth), kp.private, pub, auth))
        val big = ByteArray(300) { (it % 251).toByte() }
        assertArrayEquals(big, Ece.decrypt(Ece.encrypt(big, pub, auth, rs = 40), kp.private, pub, auth))
    }

    // ---- PKCE (RFC 7636 Appendix B)

    @Test fun pkceChallenge() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val v = Pkce.newVerifier()
        assertEquals(58, v.length)
        assertTrue(Regex("^[A-Za-z0-9._~-]{43,128}$").matches(v))
    }
}
