package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncCryptoTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test
    fun `vettore del contratto - mario`() {
        // Vettore del contratto rdpm-sync (lo stesso di SyncCrypto.cs e del server), con le 600 000 iterazioni vere.
        assertEquals("LYH1gkWICwAF8nBgnDp+hpjco7z+BEnEW50myOk2GcA=", SyncCrypto.authSecret("mario", "correct horse battery staple"))
    }

    @Test
    fun `il nome utente non bada a spazi e maiuscole`() {
        assertEquals("mario", SyncCrypto.normalizeUser("  Mario "))
        assertArrayEquals(SyncCrypto.salt("mario"), SyncCrypto.salt(" MARIO"))
    }

    @Test
    fun `pbkdf2 calcolato qui - vettori RFC 7914 e noti`() {
        val salt = "salt".toByteArray()
        assertEquals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            SyncCrypto.pbkdf2Bytes("password".toByteArray(), salt, 1).hex())
        assertEquals("ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            SyncCrypto.pbkdf2Bytes("password".toByteArray(), salt, 2).hex())
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            SyncCrypto.pbkdf2Bytes("password".toByteArray(), salt, 4096).hex())
    }

    @Test
    fun `pbkdf2 del sistema e quello calcolato qui coincidono`() {
        val salt = SyncCrypto.salt("anna")
        assertArrayEquals(SyncCrypto.pbkdf2Bytes("ascii pass 123".toByteArray(), salt, 1000), SyncCrypto.pbkdf2("ascii pass 123", salt, 1000))
        // Non ASCII: si usa sempre il calcolo in UTF-8.
        assertArrayEquals(SyncCrypto.pbkdf2Bytes("perché è così".toByteArray(Charsets.UTF_8), salt, 1000), SyncCrypto.pbkdf2("perché è così", salt, 1000))
    }

    @Test
    fun `hkdf - RFC 5869 caso 1 e caso 3 senza sale`() {
        val okm1 = SyncCrypto.hkdf(hex("0b".repeat(22)), hex("f0f1f2f3f4f5f6f7f8f9"), 42, hex("000102030405060708090a0b0c"))
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm1.hex())
        val okm3 = SyncCrypto.hkdf(hex("0b".repeat(22)), ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm3.hex())
    }

    @Test
    fun `password non ASCII - stesso segreto per le due strade`() {
        val a = SyncCrypto.authSecret("luca", "città", 50)
        val manual = java.util.Base64.getEncoder().encodeToString(
            SyncCrypto.hkdf(SyncCrypto.pbkdf2Bytes("città".toByteArray(), SyncCrypto.salt("luca"), 50), "rdpm-sync/v1/auth".toByteArray(), 32),
        )
        assertEquals(manual, a)
    }
}
