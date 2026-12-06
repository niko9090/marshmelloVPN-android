package io.github.niko9090.marshmellovpn.core

import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64

/** Una coppia di chiavi WireGuard in base64: la privata resta sul telefono, la pubblica va al server. */
data class WireGuardKeyPair(val privateKey: String, val publicKey: String) {
    override fun toString(): String = "WireGuardKeyPair(publicKey=$publicKey)"
}

/**
 * Chiavi WireGuard (Curve25519, 32 byte in base64). La moltiplicazione scalare è quella di RFC 7748 (scala di
 * Montgomery), provata con i suoi vettori; non è a tempo costante, va bene per generare una chiave sul telefono.
 */
object WireGuardKeys {
    const val KEY_SIZE = 32
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val P: BigInteger = TWO.pow(255).subtract(BigInteger.valueOf(19))
    private val A24: BigInteger = BigInteger.valueOf(121665)

    fun generate(random: SecureRandom = SecureRandom()): WireGuardKeyPair {
        val priv = ByteArray(KEY_SIZE)
        random.nextBytes(priv)
        clamp(priv)
        val pair = WireGuardKeyPair(Base64.getEncoder().encodeToString(priv), publicKeyFromPrivate(priv))
        priv.fill(0)
        return pair
    }

    fun publicKeyFromPrivate(privateKeyBase64: String): String {
        val priv = decode(privateKeyBase64) ?: throw IllegalArgumentException("La chiave privata WireGuard non è valida (servono 32 byte in base64).")
        return publicKeyFromPrivate(priv)
    }

    fun publicKeyFromPrivate(privateKey: ByteArray): String {
        val basePoint = ByteArray(KEY_SIZE).also { it[0] = 9 }
        return Base64.getEncoder().encodeToString(x25519(privateKey, basePoint))
    }

    /** Vero se è una chiave WireGuard ben formata: base64 di esattamente 32 byte (44 caratteri). */
    fun isValidKey(key: String?): Boolean = decode(key) != null

    fun decode(key: String?): ByteArray? {
        if (key == null || key.length != 44) return null
        return try {
            Base64.getDecoder().decode(key).takeIf { it.size == KEY_SIZE }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun clamp(k: ByteArray) {
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = (k[31].toInt() and 127).toByte()
        k[31] = (k[31].toInt() or 64).toByte()
    }

    /** X25519 di RFC 7748 §5: scalare e coordinata u di 32 byte (little-endian), risultato di 32 byte. */
    fun x25519(scalar: ByteArray, u: ByteArray): ByteArray {
        require(scalar.size == KEY_SIZE && u.size == KEY_SIZE) { "Scalare e coordinata u devono essere di 32 byte." }
        val k = scalar.copyOf().also { clamp(it) }
        val kn = fromLittleEndian(k)
        val uc = u.copyOf().also { it[31] = (it[31].toInt() and 127).toByte() }
        val x1 = fromLittleEndian(uc).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = false
        for (t in 254 downTo 0) {
            val kt = kn.testBit(t)
            if (swap != kt) {
                x2 = x3.also { x3 = x2 }
                z2 = z3.also { z3 = z2 }
            }
            swap = kt
            val a = (x2 + z2).mod(P)
            val aa = (a * a).mod(P)
            val b = (x2 - z2).mod(P)
            val bb = (b * b).mod(P)
            val e = (aa - bb).mod(P)
            val c = (x3 + z3).mod(P)
            val d = (x3 - z3).mod(P)
            val da = (d * a).mod(P)
            val cb = (c * b).mod(P)
            val s = (da + cb).mod(P)
            val df = (da - cb).mod(P)
            x3 = (s * s).mod(P)
            z3 = (x1 * (df * df).mod(P)).mod(P)
            x2 = (aa * bb).mod(P)
            z2 = (e * (aa + A24 * e).mod(P)).mod(P)
        }
        if (swap) {
            x2 = x3.also { x3 = x2 }
            z2 = z3.also { z3 = z2 }
        }
        val result = (x2 * z2.modPow(P - TWO, P)).mod(P)
        return toLittleEndian(result)
    }

    private fun fromLittleEndian(b: ByteArray): BigInteger = BigInteger(1, b.reversedArray())

    private fun toLittleEndian(v: BigInteger): ByteArray {
        val be = v.toByteArray() // big-endian, forse con un byte di segno in testa
        val out = ByteArray(KEY_SIZE)
        for (i in 0 until minOf(KEY_SIZE, be.size)) out[i] = be[be.size - 1 - i]
        return out
    }
}
