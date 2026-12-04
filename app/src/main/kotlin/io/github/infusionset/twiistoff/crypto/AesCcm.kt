package io.github.infusionset.twiistoff.crypto

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * AES-CCM (RFC 3610) with a 16-byte tag, implemented directly on AES-ECB so it matches the
 * reference implementation byte-for-byte (the pump's channel is AES-CCM with an 8-byte nonce,
 * tag 16, and the packet counter as AAD).
 */
object AesCcm {

    private fun ecb(key: ByteArray, block: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(block)
    }

    private fun xor(a: ByteArray, b: ByteArray, len: Int = a.size): ByteArray {
        val out = ByteArray(len)
        for (i in 0 until len) out[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        return out
    }

    /** CTR keystream block S_i (i >= 1); S_0 is used for the tag mask. */
    private fun ctrBlock(key: ByteArray, nonce: ByteArray, l: Int, i: Int): ByteArray {
        val b = ByteArray(16)
        b[0] = (l - 1).toByte()
        System.arraycopy(nonce, 0, b, 1, nonce.size)
        var v = i
        for (k in 0 until l) {
            b[15 - k] = (v and 0xFF).toByte()
            v = v ushr 8
        }
        return ecb(key, b)
    }

    private fun cbcMac(key: ByteArray, aad: ByteArray, msg: ByteArray, tagLen: Int, nonce: ByteArray, l: Int): ByteArray {
        val flag = (0x40 or (((tagLen - 2) / 2) shl 3) or (l - 1)).toByte()
        val b0 = ByteArray(16)
        b0[0] = flag
        System.arraycopy(nonce, 0, b0, 1, nonce.size)
        var len = msg.size
        for (k in 0 until l) {
            b0[15 - k] = (len and 0xFF).toByte()
            len = len ushr 8
        }
        var x = ecb(key, b0)
        if (aad.isNotEmpty()) {
            val a = ByteArray(16)
            a[0] = ((aad.size ushr 8) and 0xFF).toByte()
            a[1] = (aad.size and 0xFF).toByte()
            System.arraycopy(aad, 0, a, 2, minOf(aad.size, 14))
            x = ecb(key, xor(x, a))
            if (aad.size > 14) {
                // remaining aad bytes (not needed for our 8-byte counter, kept for completeness)
                var off = 14
                while (off < aad.size) {
                    val block = ByteArray(16)
                    val n = minOf(16, aad.size - off)
                    System.arraycopy(aad, off, block, 0, n)
                    x = ecb(key, xor(x, block))
                    off += n
                }
            }
        }
        var off = 0
        while (off < msg.size) {
            val block = ByteArray(16)
            val n = minOf(16, msg.size - off)
            System.arraycopy(msg, off, block, 0, n)
            x = ecb(key, xor(x, block))
            off += n
        }
        return xor(x, ctrBlock(key, nonce, l, 0)).copyOf(tagLen)
    }

    /** Encrypt: returns ciphertext followed by the 16-byte tag. */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray, tagLen: Int = 16): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32)
        val l = 15 - nonce.size
        val tag = cbcMac(key, aad, plaintext, tagLen, nonce, l)
        val out = ByteArray(plaintext.size + tagLen)
        var off = 0
        var i = 1
        while (off < plaintext.size) {
            val ks = ctrBlock(key, nonce, l, i)
            val n = minOf(16, plaintext.size - off)
            for (k in 0 until n) out[off + k] = (plaintext[off + k].toInt() xor ks[k].toInt()).toByte()
            off += n
            i++
        }
        System.arraycopy(tag, 0, out, plaintext.size, tagLen)
        return out
    }

    /** Decrypt: input is ciphertext followed by the tag; returns null if the tag does not verify. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray, tagLen: Int = 16): ByteArray? {
        if (input.size < tagLen) return null
        val ct = input.copyOf(input.size - tagLen)
        val tag = input.copyOfRange(input.size - tagLen, input.size)
        val l = 15 - nonce.size
        val pt = ByteArray(ct.size)
        var off = 0
        var i = 1
        while (off < ct.size) {
            val ks = ctrBlock(key, nonce, l, i)
            val n = minOf(16, ct.size - off)
            for (k in 0 until n) pt[off + k] = (ct[off + k].toInt() xor ks[k].toInt()).toByte()
            off += n
            i++
        }
        val expect = cbcMac(key, aad, pt, tagLen, nonce, l)
        var ok = true
        for (k in 0 until tagLen) if (expect[k] != tag[k]) ok = false
        return if (ok) pt else null
    }
}
