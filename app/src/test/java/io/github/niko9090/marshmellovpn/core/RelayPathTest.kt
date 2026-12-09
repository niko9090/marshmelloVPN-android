package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * La strada del client del relay, decisa prima di ogni tentativo: il proxy di sistema per l'indirizzo, i nomi da
 * risolvere (il server del relay senza proxy, solo il proxy con il proxy) e l'IPv4 da togliere dalle rotte.
 */
class RelayPathTest {
    private val url = "wss://vpn.example.com:8443/v1/vpn/relay"

    private class Selector(private val answer: List<Proxy>) : ProxySelector() {
        val asked = mutableListOf<URI>()

        override fun select(uri: URI): List<Proxy> {
            asked += uri
            return answer
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    private val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example.com", 3128))

    @Test
    fun `proxy di sistema per l'indirizzo del relay`() {
        val direct = Selector(listOf(Proxy.NO_PROXY))
        assertNull(RelayPath.proxyFor(url, direct))
        // OkHttp chiede il proxy per l'indirizzo in https (wss diventa https): lo stesso qui.
        assertEquals(URI("https://vpn.example.com:8443/v1/vpn/relay"), direct.asked.single())
        assertSame(proxy, RelayPath.proxyFor(url, Selector(listOf(proxy, Proxy.NO_PROXY))))
        assertNull(RelayPath.proxyFor(url, Selector(emptyList())))
        assertNull(RelayPath.proxyFor(url, null))
        assertNull(RelayPath.proxyFor("non è un indirizzo", Selector(listOf(proxy))))
    }

    @Test
    fun `senza proxy - si risolve il nome del server del relay`() {
        val asked = mutableListOf<String>()
        val path = RelayPath.plan(url, proxy = null) { asked += it; "203.0.113.5" }
        assertEquals(RelayPath(proxy = null, pins = mapOf("vpn.example.com" to "203.0.113.5"), excludedIp = "203.0.113.5"), path)
        assertEquals(listOf("vpn.example.com"), asked)
        // Non trovato (entro i 3 s): si prova comunque col nome, e niente da togliere dalle rotte.
        assertEquals(RelayPath(), RelayPath.plan(url, proxy = null) { null })
        // Server scritto come IPv4: niente da cercare.
        asked.clear()
        assertEquals(
            RelayPath(excludedIp = "203.0.113.7"),
            RelayPath.plan("wss://203.0.113.7:8443/v1/vpn/relay", proxy = null) { asked += it; null },
        )
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `il nome da cercare - il server senza proxy, il proxy con il proxy, niente se è un numero`() {
        assertEquals("vpn.example.com", RelayPath.hostToResolve(url, proxy = null))
        assertEquals("proxy.example.com", RelayPath.hostToResolve(url, proxy))
        assertNull(RelayPath.hostToResolve("wss://203.0.113.7:8443/v1/vpn/relay", proxy = null))
        assertNull(RelayPath.hostToResolve(url, Proxy(Proxy.Type.HTTP, InetSocketAddress("10.0.0.9", 8080))))
    }

    @Test
    fun `col proxy - si risolve solo il proxy, ed è lui che esce dalle rotte`() {
        val asked = mutableListOf<String>()
        val path = RelayPath.plan(url, proxy) { asked += it; "10.0.0.8" }
        assertEquals(RelayPath(proxy = proxy, pins = mapOf("proxy.example.com" to "10.0.0.8"), excludedIp = "10.0.0.8"), path)
        // Il nome del server lo risolve il proxy.
        assertEquals(listOf("proxy.example.com"), asked)
        assertEquals(RelayPath(proxy = proxy), RelayPath.plan(url, proxy) { null })
        val literal = Proxy(Proxy.Type.HTTP, InetSocketAddress("10.0.0.9", 8080))
        asked.clear()
        assertEquals(RelayPath(proxy = literal, excludedIp = "10.0.0.9"), RelayPath.plan(url, literal) { asked += it; null })
        assertEquals(emptyList<String>(), asked)
    }
}
