package app.kestrel.linux

import app.kestrel.linux.crypto.Ed25519
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.HexFormat
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one Ed25519 verifier: RFC 8032 vectors, Project Wycheproof, and the JDK as a second opinion. */
class Ed25519Test {
    private data class Triple(val name: String, val key: String, val msg: String, val sig: String)

    private fun hex(s: String): ByteArray = HexFormat.of().parseHex(s)

    private val rfc7_1 = listOf(
        Triple("1", "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "", "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
        Triple("2", "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72", "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
        Triple("3", "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82", "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"),
        Triple("1024", "278117fc144c72340f67d0f2316e8386ceffbf2b2428c9c51fef7c597f1d426e", "08b8b2b733424243760fe426a4b54908632110a66c2f6591eabd3345e3e4eb98fa6e264bf09efe12ee50f8f54e9f77b1e355f6c50544e23fb1433ddf73be84d879de7c0046dc4996d9e773f4bc9efe5738829adb26c81b37c93a1b270b20329d658675fc6ea534e0810a4432826bf58c941efb65d57a338bbd2e26640f89ffbc1a858efcb8550ee3a5e1998bd177e93a7363c344fe6b199ee5d02e82d522c4feba15452f80288a821a579116ec6dad2b3b310da903401aa62100ab5d1a36553e06203b33890cc9b832f79ef80560ccb9a39ce767967ed628c6ad573cb116dbefefd75499da96bd68a8a97b928a8bbc103b6621fcde2beca1231d206be6cd9ec7aff6f6c94fcd7204ed3455c68c83f4a41da4af2b74ef5c53f1d8ac70bdcb7ed185ce81bd84359d44254d95629e9855a94a7c1958d1f8ada5d0532ed8a5aa3fb2d17ba70eb6248e594e1a2297acbbb39d502f1a8c6eb6f1ce22b3de1a1f40cc24554119a831a9aad6079cad88425de6bde1a9187ebb6092cf67bf2b13fd65f27088d78b7e883c8759d2c4f5c65adb7553878ad575f9fad878e80a0c9ba63bcbcc2732e69485bbc9c90bfbd62481d9089beccf80cfe2df16a2cf65bd92dd597b0707e0917af48bbb75fed413d238f5555a7a569d80c3414a8d0859dc65a46128bab27af87a71314f318c782b23ebfe808b82b0ce26401d2e22f04d83d1255dc51addd3b75a2b1ae0784504df543af8969be3ea7082ff7fc9888c144da2af58429ec96031dbcad3dad9af0dcbaaaf268cb8fcffead94f3c7ca495e056a9b47acdb751fb73e666c6c655ade8297297d07ad1ba5e43f1bca32301651339e22904cc8c42f58c30c04aafdb038dda0847dd988dcda6f3bfd15c4b4c4525004aa06eeff8ca61783aacec57fb3d1f92b0fe2fd1a85f6724517b65e614ad6808d6f6ee34dff7310fdc82aebfd904b01e1dc54b2927094b2db68d6f903b68401adebf5a7e08d78ff4ef5d63653a65040cf9bfd4aca7984a74d37145986780fc0b16ac451649de6188a7dbdf191f64b5fc5e2ab47b57f7f7276cd419c17a3ca8e1b939ae49e488acba6b965610b5480109c8b17b80e1b7b750dfc7598d5d5011fd2dcc5600a32ef5b52a1ecc820e308aa342721aac0943bf6686b64b2579376504ccc493d97e6aed3fb0f9cd71a43dd497f01f17c0e2cb3797aa2a2f256656168e6c496afc5fb93246f6b1116398a346f1a641f3b041e989f7914f90cc2c7fff357876e506b50d334ba77c225bc307ba537152f3f1610e4eafe595f6d9d90d11faa933a15ef1369546868a7f3a45a96768d40fd9d03412c091c6315cf4fde7cb68606937380db2eaaa707b4c4185c32eddcdd306705e4dc1ffc872eeee475a64dfac86aba41c0618983f8741c5ef68d3a101e8a3b8cac60c905c15fc910840b94c00a0b9d0", "0aab4c900501b3e24d7cdf4663326a3a87df5e4843b2cbdb67cbf6e460fec350aa5371b1508f9f4528ecea23c436d94b5e8fcd4f681e30a6ac00a9704a188a03"),
        Triple("SHA(abc)", "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf", "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f", "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b58909351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704"),
    )

    @Test fun rfc8032Section7_1Vectors() {
        for (v in rfc7_1) {
            val key = hex(v.key); val msg = hex(v.msg); val sig = hex(v.sig)
            assertTrue(v.name, Ed25519.verify(key, msg, sig))
            // one flipped bit anywhere in the signature or the message breaks it
            val badSig = sig.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
            assertFalse(v.name, Ed25519.verify(key, msg, badSig))
            assertFalse(v.name, Ed25519.verify(key, msg + 0, sig))
        }
    }

    // ---- Wycheproof ----

    /** A just-enough JSON reader (org.json is not available to plain JVM tests): objects, arrays, strings, numbers, literals. */
    private class Json(private val s: String) {
        private var i = 0
        fun parse(): Any? = value().also { ws(); check(i == s.length) }
        private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun value(): Any? {
            ws()
            return when (s[i]) {
                '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws()
                    if (s[i] == '}') { i++; return m }
                    while (true) { ws(); val k = str(); ws(); check(s[i++] == ':'); m[k] = value(); ws(); if (s[i++] == '}') return m } 
                    @Suppress("UNREACHABLE_CODE") m }
                '[' -> { i++; val l = ArrayList<Any?>(); ws()
                    if (s[i] == ']') { i++; return l }
                    while (true) { l.add(value()); ws(); if (s[i++] == ']') return l }
                    @Suppress("UNREACHABLE_CODE") l }
                '"' -> str()
                else -> { val st = i; while (i < s.length && s[i] !in ",]} \n\r\t") i++; val w = s.substring(st, i)
                    when (w) { "true" -> true; "false" -> false; "null" -> null; else -> w.toDouble() } }
            }
        }
        private fun str(): String {
            check(s[i++] == '"'); val sb = StringBuilder()
            while (s[i] != '"') {
                if (s[i] == '\\') { i++; when (val c = s[i++]) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                    'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(c) } }
                else sb.append(s[i++])
            }
            i++; return sb.toString()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun wycheproof(): Map<String, Any?> {
        val f = File("src/test/resources/wycheproof/ed25519_test.json")
        return Json(f.readText()).parse() as Map<String, Any?>
    }

    /**
     * valid must verify, invalid must not. The 29 "acceptable" cases (flags SmallOrderPublicKey, tcId 152 to 159, and
     * MixedOrderPublicKey, 160 to 180) are decided by the plain equation [S]B = R + [k]A: the ones Wycheproof marks as
     * acceptable are accepted or refused by it exactly as the JDK's verifier does, which this test pins below.
     */
    @Test fun wycheproofVectors() {
        val root = wycheproof()
        var valid = 0; var invalid = 0; var acceptable = 0
        val acceptableAccepted = ArrayList<Int>()
        @Suppress("UNCHECKED_CAST")
        for (g in root["testGroups"] as List<Map<String, Any?>>) {
            val key = hex(((g["publicKey"] as Map<String, Any?>)["pk"]) as String)
            for (t in g["tests"] as List<Map<String, Any?>>) {
                val id = (t["tcId"] as Double).toInt()
                val ok = Ed25519.verify(key, hex(t["msg"] as String), hex(t["sig"] as String))
                when (t["result"]) {
                    "valid" -> { valid++; assertTrue("tcId $id ${t["comment"]}", ok) }
                    "invalid" -> { invalid++; assertFalse("tcId $id ${t["comment"]}", ok) }
                    else -> { acceptable++; if (ok) acceptableAccepted.add(id)
                        assertEquals("tcId $id ${t["comment"]} (acceptable: same answer as the JDK)", jdkVerify(key, hex(t["msg"] as String), hex(t["sig"] as String)), ok) }
                }
            }
        }
        assertEquals(210, valid + invalid + acceptable)
        assertEquals(117, valid); assertEquals(64, invalid); assertEquals(29, acceptable)
        // the plain equation accepts all 29 (small-order and mixed-order keys with signatures that satisfy it)
        assertEquals((152..180).toList(), acceptableAccepted)
    }

    // ---- the JDK as a second opinion ----

    private val spki = hex("302a300506032b6570032100")

    /** The JDK's answer: false for anything it refuses to load or to check. */
    private fun jdkVerify(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = try {
        val pub = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki + key))
        Signature.getInstance("Ed25519").run { initVerify(pub); update(msg); verify(sig) }
    } catch (_: Exception) { false }

    @Test fun agreesWithTheJdkOnRandomAndDamagedInput() {
        val rnd = Random(8032)
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        var checked = 0
        repeat(1000) {
            val kp = kpg.generateKeyPair()
            val key = kp.public.encoded.copyOfRange(12, 44)
            val msg = ByteArray(rnd.nextInt(301)).also { rnd.nextBytes(it) }
            val sig = Signature.getInstance("Ed25519").run { initSign(kp.private); update(msg); sign() }
            fun same(k: ByteArray, m: ByteArray, s: ByteArray, expect: Boolean?, what: String) {
                val ours = Ed25519.verify(k, m, s)
                assertEquals("$what #$it", jdkVerify(k, m, s), ours)
                if (expect != null) assertEquals("$what #$it", expect, ours)
                checked++
            }
            same(key, msg, sig, true, "genuine")
            if (msg.isNotEmpty()) same(key, msg.copyOf().also { b -> val p = rnd.nextInt(b.size); b[p] = (b[p].toInt() xor (1 shl rnd.nextInt(8))).toByte() }, sig, false, "message bit")
            same(key, msg + 7, sig, false, "message lengthened")
            same(key, msg, sig.copyOf().also { b -> val p = rnd.nextInt(64); b[p] = (b[p].toInt() xor (1 shl rnd.nextInt(8))).toByte() }, null, "signature bit")
            same(key, msg, key.let { sig.copyOf().also { b -> b[63] = (b[63].toInt() or 0xe0).toByte() } }, false, "S too large")
            same(key.copyOf().also { b -> val p = rnd.nextInt(32); b[p] = (b[p].toInt() xor (1 shl rnd.nextInt(8))).toByte() }, msg, sig, null, "key bit")
            same(key, msg, sig.copyOf(63), false, "signature truncated")
            same(key, msg, sig + 0, false, "signature lengthened")
            same(key.copyOf(31), msg, sig, false, "key truncated")
            same(key + 0, msg, sig, false, "key lengthened")
        }
        assertTrue(checked > 9000)
    }

    // ---- hand-made edge cases ----

    @Test fun malformedInputIsFalseNeverAnException() {
        val key = hex(rfc7_1[1].key); val msg = hex(rfc7_1[1].msg); val sig = hex(rfc7_1[1].sig)
        assertTrue(Ed25519.verify(key, msg, sig))
        assertFalse(Ed25519.verify(ByteArray(0), msg, sig))
        assertFalse(Ed25519.verify(key, msg, ByteArray(0)))
        assertFalse(Ed25519.verify(ByteArray(32), msg, ByteArray(64)))
        // key with y = p (non-canonical) and y = p + 1 (a canonical y plus p)
        val yp = hex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")
        assertFalse(Ed25519.verify(yp, msg, sig))
        val yp1 = hex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")
        assertFalse("y = p + 1 (a non-canonical 1)", Ed25519.verify(yp1, msg, sig))
        // R non-canonical (y = p + 1, and y = p) with the real S
        assertFalse(Ed25519.verify(key, msg, yp1 + sig.copyOfRange(32, 64)))
        assertFalse(Ed25519.verify(key, msg, yp + sig.copyOfRange(32, 64)))
        // S = L (and S = L + the real S) refused though S mod L would verify
        val l = java.math.BigInteger.TWO.pow(252) + java.math.BigInteger("27742317777372353535851937790883648493")
        val s = java.math.BigInteger(1, sig.copyOfRange(32, 64).reversedArray())
        val sBig = (s + l).toByteArray().reversedArray().copyOf(32)
        assertFalse(Ed25519.verify(key, msg, sig.copyOf(32) + sBig))
        // a point off the curve (y = 2 has no x)
        val off = ByteArray(32).also { it[0] = 2 }
        assertFalse(Ed25519.verify(off, msg, sig))
        // x = 0 with the sign bit set (y = 1, minus zero)
        val minusZero = ByteArray(32).also { it[0] = 1; it[31] = 0x80.toByte() }
        assertFalse(Ed25519.verify(minusZero, msg, sig))
    }

    // ---- the PEM key ----

    private fun repoFile(p: String): File = listOf(File(p), File("../$p")).first { it.exists() }

    @Test fun readsTheImageSigningKey() {
        val pem = repoFile("rootfs/keys/image-signing.pub").readText()
        val key = Ed25519.publicKeyFromPem(pem)
        assertNotNull(key)
        assertEquals(32, key!!.size)
        // the same 32 bytes the JDK reads from the same PEM
        val der = java.util.Base64.getMimeDecoder().decode(pem.lines().filter { !it.startsWith("-----") }.joinToString(""))
        assertArrayEquals(der.copyOfRange(12, 44), key)
    }

    @Test fun refusesMalformedPem() {
        val good = repoFile("rootfs/keys/image-signing.pub").readText()
        assertNull(Ed25519.publicKeyFromPem(""))
        assertNull(Ed25519.publicKeyFromPem("-----BEGIN PUBLIC KEY-----\n-----END PUBLIC KEY-----\n"))
        assertNull(Ed25519.publicKeyFromPem("-----BEGIN PUBLIC KEY-----\n!!!notbase64!!!\n-----END PUBLIC KEY-----"))
        assertNull(Ed25519.publicKeyFromPem(good.replace("MCowBQYDK2Vw", "MCowBQYDK2Vx")))
        // wrong length: one byte short, one byte long
        val der = java.util.Base64.getMimeDecoder().decode(good.lines().filter { !it.startsWith("-----") }.joinToString(""))
        fun pem(b: ByteArray) = "-----BEGIN PUBLIC KEY-----\n" + java.util.Base64.getEncoder().encodeToString(b) + "\n-----END PUBLIC KEY-----\n"
        assertNull(Ed25519.publicKeyFromPem(pem(der.copyOf(43))))
        assertNull(Ed25519.publicKeyFromPem(pem(der + 0)))
        assertNotNull(Ed25519.publicKeyFromPem(pem(der)))
        // an RSA-looking or EC key (other prefix) is not an Ed25519 key
        assertNull(Ed25519.publicKeyFromPem(pem(ByteArray(44))))
    }
}
