package org.openclips.app.proto

import org.bouncycastle.asn1.x9.ECNamedCurveTable
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.EAXBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Port of openclips/crypto.py (MIT). Formulas documented in openclips docs/PROTOCOL.md. */
object Crypto {
    private val HKDF_LABEL = "links-session-key-hkdf-sha256".toByteArray()
    const val TAG_SIZE = 12
    private val curve = ECNamedCurveTable.getByName("secp256r1")

    fun hmac(key: ByteArray, msg: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(key, "HmacSHA256")); return m.doFinal(msg)
    }

    private fun be32(x: BigInteger): ByteArray {
        val b = x.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    /** Random P-256 private scalar. */
    fun generateHostPrivate(): BigInteger {
        val rnd = SecureRandom()
        while (true) {
            val d = BigInteger(256, rnd)
            if (d.signum() > 0 && d < curve.n) return d
        }
    }

    /** Uncompressed X || Y (64 bytes) of d*G. */
    fun hostPublic64(d: BigInteger): ByteArray {
        val q = curve.g.multiply(d).normalize()
        return be32(q.affineXCoord.toBigInteger()) + be32(q.affineYCoord.toBigInteger())
    }

    /** SHA256(S.x_le || S.y_le) with S = d * lensPub. */
    fun derivePairingKey(d: BigInteger, lensPub64: ByteArray): ByteArray {
        require(lensPub64.size == 64) { "lens public key must be 64 bytes" }
        val lens = curve.curve.createPoint(BigInteger(1, lensPub64.copyOfRange(0, 32)), BigInteger(1, lensPub64.copyOfRange(32, 64)))
        val s = lens.multiply(d).normalize()
        val xLe = be32(s.affineXCoord.toBigInteger()).reversedArray()
        val yLe = be32(s.affineYCoord.toBigInteger()).reversedArray()
        return MessageDigest.getInstance("SHA-256").digest(xLe + yLe)
    }

    fun appProof(pk: ByteArray, appNonce: ByteArray, lensNonce: ByteArray) = hmac(pk, byteArrayOf(1) + appNonce + lensNonce)
    fun lensProof(pk: ByteArray, appNonce: ByteArray, lensNonce: ByteArray) = hmac(pk, byteArrayOf(2) + appNonce + lensNonce)

    fun deriveKeys48(pk: ByteArray, appNonce: ByteArray, lensNonce: ByteArray): ByteArray {
        val info = appNonce + lensNonce
        val prk = hmac(HKDF_LABEL, pk)
        val t1 = hmac(prk, info + byteArrayOf(1))
        val t2 = hmac(prk, t1 + info + byteArrayOf(2))
        return t1 + t2.copyOfRange(0, 16)
    }

    fun eax(encrypt: Boolean, key: ByteArray, nonce: ByteArray, input: ByteArray): ByteArray {
        val c = EAXBlockCipher(AESEngine.newInstance())
        c.init(encrypt, AEADParameters(KeyParameter(key), TAG_SIZE * 8, nonce))
        val out = ByteArray(c.getOutputSize(input.size))
        var n = c.processBytes(input, 0, input.size, out, 0)
        n += c.doFinal(out, n)
        return out.copyOf(n)
    }
}

/** AES-EAX channel for one connection, host ("app") side unless [lensRole]. */
class SecureSession(pairingKey: ByteArray, appNonce: ByteArray, lensNonce: ByteArray, lensRole: Boolean = false) {
    private val rxKey: ByteArray
    private val txKey: ByteArray
    private val nonceBase: ByteArray
    var rxCounter = 0; private set
    var txCounter = 0; private set

    init {
        val k = Crypto.deriveKeys48(pairingKey, appNonce, lensNonce)
        val appRx = k.copyOfRange(0, 16); val appTx = k.copyOfRange(16, 32)
        if (lensRole) { rxKey = appTx; txKey = appRx } else { rxKey = appRx; txKey = appTx }
        nonceBase = k.copyOfRange(32, 48)
    }

    private fun nonce(c: Int) = nonceBase + byteArrayOf((c and 0xFF).toByte(), ((c shr 8) and 0xFF).toByte(), ((c shr 16) and 0xFF).toByte())

    @Synchronized
    fun encrypt(plaintext: ByteArray): ByteArray {
        txCounter++
        return Crypto.eax(true, txKey, nonce(txCounter), plaintext)
    }

    /** null (counter untouched) when the tag does not verify. */
    @Synchronized
    fun decrypt(data: ByteArray): ByteArray? {
        if (data.size < Crypto.TAG_SIZE) return null
        val c = rxCounter + 1
        return try {
            val pt = Crypto.eax(false, rxKey, nonce(c), data)
            rxCounter = c; pt
        } catch (e: Exception) { null }
    }
}
