package io.github.infusionset.twiistoff.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 5869 HKDF with SHA-256: extract(salt, ikm) -> prk ; expand(prk, info, len) -> okm.
 */
object Hkdf {
    fun sha256(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // extract
        val saltKey = SecretKeySpec(salt ?: ByteArray(32), "HmacSHA256")
        mac.init(saltKey)
        val prk = mac.doFinal(ikm)
        // expand
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var done = 0
        var i = 1
        while (done < length) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(i.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - done)
            System.arraycopy(t, 0, out, done, n)
            done += n
            i++
        }
        return out
    }
}
