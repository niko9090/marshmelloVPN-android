package io.github.niko9090.marshmellovpn.core

import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Segreto di accesso per il server (contratto rdpm-sync, identico a `SyncCrypto.cs` di Windows): dalla password si ricava
 * con PBKDF2-SHA256 (600 000 iterazioni, sale = SHA256("rdpm-sync/v1/salt/" + utente minuscolo)) una chiave madre e da
 * questa, con HKDF-SHA256 (info «rdpm-sync/v1/auth»), il segreto in base64. Al server va solo il segreto, mai la password.
 */
object SyncCrypto {
    const val ITERATIONS = 600_000
    private const val HMAC = "HmacSHA256"

    fun normalizeUser(username: String): String = username.trim().lowercase(Locale.ROOT)

    fun salt(username: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(("rdpm-sync/v1/salt/" + normalizeUser(username)).toByteArray(Charsets.UTF_8))

    /** Il segreto di accesso (circa un secondo con le iterazioni vere: da chiamare fuori dal thread principale). */
    fun authSecret(username: String, password: String, iterations: Int = ITERATIONS): String {
        val master = pbkdf2(password, salt(username), iterations)
        try {
            return Base64.getEncoder().encodeToString(hkdf(master, "rdpm-sync/v1/auth".toByteArray(Charsets.US_ASCII), 32))
        } finally {
            master.fill(0)
        }
    }

    /**
     * PBKDF2-HMAC-SHA256 sulla password in UTF-8. Per password solo ASCII si prova prima l'implementazione del sistema
     * (più veloce; per l'ASCII tutti i fornitori danno gli stessi byte), altrimenti il calcolo qui sotto.
     */
    fun pbkdf2(password: String, salt: ByteArray, iterations: Int, length: Int = 32): ByteArray {
        if (password.isNotEmpty() && password.all { it.code in 1..127 }) {
            try {
                val spec = PBEKeySpec(password.toCharArray(), salt, iterations, length * 8)
                try {
                    return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                } finally {
                    spec.clearPassword()
                }
            } catch (_: Exception) {
                // nessun fornitore adatto: si calcola qui
            }
        }
        return pbkdf2Bytes(password.toByteArray(Charsets.UTF_8), salt, iterations, length)
    }

    /** PBKDF2-HMAC-SHA256 calcolato qui (RFC 8018), byte per byte. */
    fun pbkdf2Bytes(password: ByteArray, salt: ByteArray, iterations: Int, length: Int = 32): ByteArray {
        require(iterations >= 1) { "Iterazioni non valide." }
        val mac = Mac.getInstance(HMAC)
        // Una chiave HMAC vuota vale come un byte zero (entrambe si allungano a zeri): SecretKeySpec non accetta il vuoto.
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, HMAC))
        val out = ByteArray(length)
        var block = 1
        var pos = 0
        while (pos < length) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val n = minOf(t.size, length - pos)
            t.copyInto(out, pos, 0, n)
            pos += n
            block++
        }
        return out
    }

    /** HKDF-SHA256 (RFC 5869); sale assente = 32 byte a zero, come .NET `HKDF.DeriveKey` senza sale. */
    fun hkdf(ikm: ByteArray, info: ByteArray, length: Int, salt: ByteArray? = null): ByteArray {
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(if (salt == null || salt.isEmpty()) ByteArray(32) else salt, HMAC))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, HMAC))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            t.copyInto(out, pos, 0, n)
            pos += n
            counter++
        }
        prk.fill(0)
        return out
    }
}
