package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RdpmConfigFileTest {
    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.use { String(it.readBytes(), Charsets.UTF_8) }

    private fun errors(text: String): List<String> = try {
        RdpmConfigFile.parse(text)
        fail("doveva essere rifiutato")
        emptyList()
    } catch (e: ConfigFileException) {
        e.errors
    }

    @Test
    fun `riassunto prima di applicare - account, solo VPN, solo modulo`() {
        val account = ImportSummary.of(RdpmConfigFile.parse(fixture("esempio-account.rdpmconfig")))
        assertEquals(ImportKind.Account, account.kind)
        assertEquals("ufficio-mario", account.username)
        assertEquals(ImportSummary.FROM_SERVER, account.networks)
        assertTrue(account.warnings.isEmpty())
        val code = ImportSummary.of(RdpmConfigFile.parse(fixture("esempio-codice.rdpmconfig")))
        assertEquals(ImportKind.FormOnly, code.kind)
        val key = WireGuardKeys.generate().privateKey
        val conf = listOf(
            "[Interface]", "PrivateKey = $key", "Address = 10.66.0.7/32", "DNS = 9.9.9.9", "[Peer]",
            "PublicKey = YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=", "Endpoint = vpn.example.com:51820", "AllowedIPs = 0.0.0.0/0",
        ).joinToString("\n")
        val vpn = ImportSummary.of(RdpmConfigFile.parse(conf))
        assertEquals(ImportKind.VpnOnly, vpn.kind)
        assertEquals("vpn.example.com:51820", vpn.endpoint)
        assertEquals("9.9.9.9", vpn.dns)
        assertEquals(listOf(ImportSummary.ALL_TRAFFIC_WARNING), vpn.warnings)
        val http = ImportSummary.of(RdpmConfigFile.parse("""{"server":{"url":"http://vpn.example.com:8080","codiceRegistrazione":"x"}}"""))
        assertEquals(ServerUrl.HTTPS_NEEDED, http.warnings.first())
        assertTrue(http.warnings.last().startsWith("Per sicurezza"))
        // Senza un indirizzo «https://» non si entra (N1-bis): lo dice già la conferma.
        val lan = ImportSummary.of(RdpmConfigFile.parse("""{"server":{"url":"http://192.168.1.10:8787","codiceRegistrazione":"x"}}"""))
        assertEquals(listOf(ServerUrl.HTTPS_NEEDED), lan.warnings)
        assertTrue(code.warnings.isEmpty())
    }

    @Test
    fun `esempio con account`() {
        val f = RdpmConfigFile.parse(fixture("esempio-account.rdpmconfig"))
        assertEquals("https://vpn.example.com:8443/", f.serverUrl)
        assertEquals("", f.serverUrlInside)
        assertEquals("ufficio-mario", f.username)
        assertEquals("frase segreta di esempio", f.password)
        assertTrue(f.hasAccount)
        assertTrue(f.hasSecrets)
        val vpn = f.vpn!!
        assertEquals("vpn.example.com:51820", vpn.endpoint)
        assertEquals("YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=", vpn.serverPublicKey)
        assertTrue(vpn.requestKeyFromServer)
        assertEquals("10.66.0.0/24", vpn.effectiveAllowedIPs)
        assertEquals(25, vpn.keepalive)
        assertFalse(f.toString().contains("frase segreta"))
    }

    @Test
    fun `esempio con codice di registrazione`() {
        val f = RdpmConfigFile.parse(fixture("esempio-codice.rdpmconfig"))
        assertEquals("https://vpn.example.com:8443/", f.serverUrl)
        assertEquals("http://10.66.0.1:8787/", f.serverUrlInside)
        assertEquals("codice-di-esempio-non-vero", f.registrationCode)
        assertFalse(f.hasAccount)
        assertEquals(listOf("https://vpn.example.com:8443/", "http://10.66.0.1:8787/"), f.serverCandidates())
        val vpn = f.vpn!!
        assertEquals("10.66.0.1", vpn.dns)
        assertEquals("10.66.0.0/24", vpn.network)
    }

    @Test
    fun `commenti, virgole finali e BOM`() {
        val text = "﻿{\n // commento\n \"server\": { \"url\": \"vpn.example.com:8443\", },\n" +
            " \"vpn\": { \"endpoint\": \"vpn.example.com:51820\", \"chiavePubblicaServer\": \"YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=\" },\n}"
        val f = RdpmConfigFile.parse(text)
        assertEquals("https://vpn.example.com:8443/", f.serverUrl)
        assertNotNull(f.vpn)
    }

    @Test
    fun `tutti gli errori insieme`() {
        val e = errors(
            """{"formato":"altro","versione":2,"account":{"utente":"x"},
               "vpn":{"endpoint":"senza-porta","chiavePubblicaServer":"corta","rete":"10.66.0.0","keepalive":-1,"richiediChiaveAlServer":"si","dns":"nome"}}""",
        )
        assertTrue(e.any { it.contains("«formato»") })
        assertTrue(e.any { it.contains("versione 2") })
        assertTrue(e.any { it.contains("sia «utente» sia «password»") })
        assertTrue(e.any { it.contains("«vpn.endpoint»") })
        assertTrue(e.any { it.contains("«vpn.chiavePubblicaServer»") })
        assertTrue(e.any { it.contains("«vpn.rete»") })
        assertTrue(e.any { it.contains("«vpn.keepalive»") })
        assertTrue(e.any { it.contains("«vpn.richiediChiaveAlServer»") })
        assertTrue(e.any { it.contains("«vpn.dns»") })
    }

    @Test
    fun `chiave dal server senza indirizzo del server`() {
        val e = errors("""{"vpn":{"endpoint":"vpn.example.com:51820","chiavePubblicaServer":"YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=","richiediChiaveAlServer":true}}""")
        assertEquals(listOf("Con «richiediChiaveAlServer» serve l'indirizzo del server («server.url»)."), e)
    }

    @Test
    fun `file vuoto, non JSON, sezione sbagliata`() {
        assertEquals(listOf("Il file è vuoto."), errors("   "))
        assertTrue(errors("{ non json").single().startsWith("Il file non è un JSON valido"))
        assertTrue(errors("ciao").single().contains("né un .conf WireGuard"))
        assertTrue(errors("""{"server":"x"}""").any { it.contains("«server» deve essere un oggetto JSON") })
        assertTrue(errors("""{"formato":"rdpmconfig"}""").single().contains("non contiene niente di utile"))
        assertTrue(errors("""{"server":{"url":"ftp://x"}}""").any { it.contains("non è un indirizzo valido") })
    }

    @Test
    fun `messaggio con più errori numerati`() {
        try {
            RdpmConfigFile.parse("""{"vpn":{}}""")
            fail()
        } catch (e: ConfigFileException) {
            assertTrue(e.message!!.startsWith("1) "))
        }
    }

    @Test
    fun `un conf WireGuard vale come file di configurazione`() {
        val key = WireGuardKeys.generate()
        val conf = "[Interface]\nPrivateKey = ${key.privateKey}\nAddress = 10.66.0.9/32\n\n[Peer]\n" +
            "PublicKey = YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=\nEndpoint = vpn.example.com:51820\n" +
            "LanEndpoint = 192.168.1.10:51820\nAllowedIPs = 10.66.0.0/24\nPersistentKeepalive = 25\n"
        val f = RdpmConfigFile.parse(conf)
        assertTrue(f.fromWireGuardConf)
        assertTrue(f.hasSecrets)
        assertEquals(key.privateKey, f.vpn!!.privateKey)
        assertEquals("10.66.0.9/32", f.vpn!!.address)
        assertEquals("192.168.1.10:51820", f.vpn!!.lanEndpoint)
        assertFalse(f.vpn!!.requestKeyFromServer)
        assertEquals("", f.vpn!!.relay)
    }

    @Test
    fun `un conf WireGuard con la chiave Relay`() {
        val key = WireGuardKeys.generate()
        val conf = "[Interface]\nPrivateKey = ${key.privateKey}\nAddress = 10.66.0.9/32\n\n[Peer]\n" +
            "PublicKey = YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=\nEndpoint = vpn.example.com:51820\n" +
            "Relay = wss://vpn.example.com:8443/v1/vpn/relay\nAllowedIPs = 10.66.0.0/24\n"
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RdpmConfigFile.parse(conf).vpn!!.relay)
        // Una chiave Relay non valida non rifiuta il file: si ignora quando si sceglie l'indirizzo.
        val bad = conf.replace("wss://", "http://")
        assertEquals("http://vpn.example.com:8443/v1/vpn/relay", RdpmConfigFile.parse(bad).vpn!!.relay)
    }

    @Test
    fun `conf WireGuard con una chiave precondivisa - rifiutato, non accettato in silenzio`() {
        // L'app non usa la PresharedKey: prima la toglieva senza dirlo, e col server che la chiede ogni handshake restava a
        // metà per sempre (il server riceve gli inizi, la sua risposta il telefono la scarta).
        val key = WireGuardKeys.generate()
        val psk = WireGuardKeys.generate().privateKey
        val conf = "[Interface]\nPrivateKey = ${key.privateKey}\nAddress = 10.66.0.9/32\n\n[Peer]\n" +
            "PublicKey = YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE=\nPresharedKey = $psk\n" +
            "Endpoint = vpn.example.com:51820\nAllowedIPs = 10.66.0.0/24\n"
        try {
            RdpmConfigFile.parse(conf)
            fail()
        } catch (e: ConfigFileException) {
            assertTrue(e.message, e.message!!.contains("PresharedKey"))
            // Il messaggio non ripete la chiave.
            assertFalse(e.message, e.message!!.contains(psk))
        }
        // Una riga vuota non è una chiave: il file va.
        assertTrue(RdpmConfigFile.parse(conf.replace("PresharedKey = $psk", "PresharedKey =")).fromWireGuardConf)
    }

    @Test
    fun `conf WireGuard con chiave sbagliata`() {
        val e = errors("[Interface]\nPrivateKey = x\nAddress = 10.66.0.9/32\n[Peer]\nPublicKey = y\nEndpoint = h:1\nAllowedIPs = 10.66.0.0/24\n")
        assertTrue(e.any { it.startsWith("La chiave privata non è valida") })
    }
}
