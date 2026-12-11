package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** L'indirizzo del server nella sua rete, come lo pubblica adesso nell'elenco dei PC (`lanEndpoint` di `v1/vpn/overview`). */
class ServerLanTest {
    private val registered = VpnProfile(
        deviceName = "Telefono", address = "10.66.0.11/32", endpoint = "vpn.example.com:51820",
        lanEndpoint = "192.168.1.199:51820", serverPublicKey = "YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=",
    )

    @Test
    fun `indirizzo valido - quattro numeri e la porta`() {
        assertEquals("192.168.1.170:51820", ServerLan.normalize("192.168.1.170:51820"))
        assertEquals("192.168.1.170:51820", ServerLan.normalize("  192.168.1.170:51820\n"))
        assertEquals("10.0.0.1:1", ServerLan.normalize("10.0.0.1:1"))
    }

    @Test
    fun `indirizzo non valido - vuoto`() {
        for (bad in listOf(
            null, "", " ", "192.168.1.170", "192.168.1.170:", "192.168.1.170:0", "192.168.1.170:70000",
            "192.168.1:51820", "192.168.1.170.5:51820", "192.168.1.256:51820", "192.168.01.170:51820",
            "casa.example:51820", "server:51820", "127.0.0.1:51820", "0.0.0.0:51820", "fe80::1:51820",
            "192.168.1.170:51820 extra", "http://192.168.1.170:51820",
        )) {
            assertEquals(bad ?: "null", "", ServerLan.normalize(bad))
        }
    }

    @Test
    fun `il server ha traslocato - il profilo prende l'indirizzo nuovo e nient'altro`() {
        val next = ServerLan.follow(registered, "192.168.1.170:51820")!!
        assertEquals("192.168.1.170:51820", next.lanEndpoint)
        assertEquals(registered.copy(lanEndpoint = "192.168.1.170:51820"), next)
    }

    @Test
    fun `un profilo registrato senza indirizzo di casa lo riceve`() {
        val next = ServerLan.follow(registered.copy(lanEndpoint = ""), "192.168.1.170:51820")!!
        assertEquals("192.168.1.170:51820", next.lanEndpoint)
    }

    @Test
    fun `niente da cambiare - stesso indirizzo, server che non lo pubblica, valore non valido`() {
        assertNull(ServerLan.follow(registered, "192.168.1.199:51820"))
        assertNull(ServerLan.follow(registered, ""))
        assertNull(ServerLan.follow(registered, null))
        assertNull(ServerLan.follow(registered, "casa.example:51820"))
    }

    @Test
    fun `un profilo importato a mano non si tocca`() {
        assertNull(ServerLan.follow(registered.copy(manual = true), "192.168.1.170:51820"))
    }
}
