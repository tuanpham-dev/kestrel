package app.kestrel.linux.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/**
 * Ed25519 signature verification (RFC 8032 section 5.1), the same on every Android version: the platform's
 * own provider exists only from Android 13. Written from the RFC (decoding 5.1.3, addition 5.1.4, verify
 * 5.1.7) over [BigInteger] and SHA-512; extended coordinates, not constant time (it handles public data only).
 *
 * Strict where the RFC leaves room: the signature is exactly 64 bytes, `S < L`, the key and `R` are canonical
 * (`y < p`), and the plain equation `[S]B = R + [k]A` is checked by comparing encodings, so a non-canonical
 * `R` can never match. Small-order keys are not rejected by themselves; the equation decides.
 *
 * The public key must come from the APK (an asset), never from fetched data: this class checks a signature, it
 * does not decide whom to trust.
 */
object Ed25519 {
    private val P = BigInteger.valueOf(2).pow(255) - BigInteger.valueOf(19)
    private val L = BigInteger.valueOf(2).pow(252) + BigInteger("27742317777372353535851937790883648493")
    private val D = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).m()
    private val D2 = D.shiftLeft(1).m()
    private val SQRT_M1 = BigInteger.valueOf(2).modPow((P - BigInteger.ONE).shiftRight(2), P)

    /** Extended homogeneous coordinates (X : Y : Z : T), x = X/Z, y = Y/Z, xy = T/Z. */
    private class Pt(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val IDENTITY = Pt(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    private val BASE: Pt = decode(le32((BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P)).m()))!!

    private val SPKI_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    /** True only for a valid signature; false (never an exception) for any malformed input. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val a = decode(publicKey) ?: return false
        val rBytes = signature.copyOfRange(0, 32)
        val s = fromLe(signature.copyOfRange(32, 64))
        if (s >= L) return false
        val md = MessageDigest.getInstance("SHA-512")
        md.update(rBytes); md.update(publicKey); md.update(message)
        val k = fromLe(md.digest()).mod(L)
        // [S]B - [k]A, both scalars in one pass (Shamir's trick)
        val negA = Pt((P - a.x).m(), a.y, a.z, (P - a.t).m())
        val sum = add(BASE, negA)
        var acc = IDENTITY
        for (i in maxOf(s.bitLength(), k.bitLength()) - 1 downTo 0) {
            acc = add(acc, acc)
            val sb = s.testBit(i)
            val kb = k.testBit(i)
            if (sb && kb) acc = add(acc, sum) else if (sb) acc = add(acc, BASE) else if (kb) acc = add(acc, negA)
        }
        return encode(acc).contentEquals(rBytes)
    }

    /** The 32 key bytes of a SubjectPublicKeyInfo PEM (prefix `302a300506032b6570032100` + key), else null. */
    fun publicKeyFromPem(pem: String): ByteArray? {
        val body = pem.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("-----") }.joinToString("")
        val der = try { Base64.getDecoder().decode(body) } catch (_: IllegalArgumentException) { return null }
        if (der.size != SPKI_PREFIX.size + 32) return null
        for (i in SPKI_PREFIX.indices) if (der[i] != SPKI_PREFIX[i]) return null
        return der.copyOfRange(SPKI_PREFIX.size, der.size)
    }

    private fun BigInteger.m(): BigInteger = mod(P)

    private fun fromLe(b: ByteArray): BigInteger = BigInteger(1, b.reversedArray())

    private fun le32(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        for (i in 0 until 32) { val j = be.size - 1 - i; if (j >= 0) out[i] = be[j] }
        return out
    }

    /** RFC 8032 5.1.4, the unified addition (also correct for doubling). */
    private fun add(p: Pt, q: Pt): Pt {
        val a = ((p.y - p.x) * (q.y - q.x)).m()
        val b = ((p.y + p.x) * (q.y + q.x)).m()
        val c = (p.t * D2 * q.t).m()
        val d = (p.z.shiftLeft(1) * q.z).m()
        val e = b - a
        val f = d - c
        val g = d + c
        val h = b + a
        return Pt((e * f).m(), (g * h).m(), (f * g).m(), (e * h).m())
    }

    private fun encode(p: Pt): ByteArray {
        val zi = p.z.modInverse(P)
        val x = (p.x * zi).m()
        val y = (p.y * zi).m()
        val out = le32(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    /** RFC 8032 5.1.3; null for `y >= p`, a point off the curve, or `x = 0` with the sign bit set. */
    private fun decode(b: ByteArray): Pt? {
        val sign = (b[31].toInt() and 0x80) != 0
        val c = b.copyOf()
        c[31] = (c[31].toInt() and 0x7f).toByte()
        val y = fromLe(c)
        if (y >= P) return null
        val y2 = (y * y).m()
        val u = (y2 - BigInteger.ONE).m()
        val v = (D * y2 + BigInteger.ONE).m()
        val v3 = (v * v * v).m()
        val v7 = (v3 * v3 * v).m()
        var x = (u * v3 * (u * v7).m().modPow((P - BigInteger.valueOf(5)).shiftRight(3), P)).m()
        val vx2 = (v * x * x).m()
        if (vx2 != u) {
            if (vx2 != (P - u).m()) return null
            x = (x * SQRT_M1).m()
        }
        if (x.signum() == 0 && sign) return null
        if (x.testBit(0) != sign) x = (P - x).m()
        return Pt(x, y, BigInteger.ONE, (x * y).m())
    }
}
