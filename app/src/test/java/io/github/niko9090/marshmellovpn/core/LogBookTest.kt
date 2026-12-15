package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneOffset

/**
 * Il registro che l'utente condivide dall'app («Condividi registro»): righe con data e ora, solo le ultime, anche dopo
 * un riavvio dell'app, e mai chiavi o token.
 */
class LogBookTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** 15/12/2026 16:44:00 UTC. */
    private var clock = 1_797_353_040_000L

    private fun book(maxLines: Int = 1_000) = LogBook(tmp.root.resolve("registro.txt"), maxLines, { clock }, ZoneOffset.UTC)

    @Test
    fun `ogni riga con data e ora`() {
        val book = book()
        book.add("Provo WireGuard in UDP (endpoint pubblico)")
        clock += 20_500
        book.add("Provo via HTTPS (wss://server.example.com:8443/v1/vpn/relay)")
        assertEquals(
            listOf(
                "2026-12-15 16:44:00 Provo WireGuard in UDP (endpoint pubblico)",
                "2026-12-15 16:44:20 Provo via HTTPS (wss://server.example.com:8443/v1/vpn/relay)",
            ),
            book.lines(),
        )
    }

    @Test
    fun `solo le ultime righe, anche dopo un riavvio dell'app`() {
        val book = book(maxLines = 3)
        repeat(10) { book.add("riga $it") }
        assertEquals(listOf("riga 7", "riga 8", "riga 9"), book.lines().map { it.substringAfter("00 ") })
        // Un processo nuovo (Samsung chiude l'app, il telefono si riavvia) ritrova le stesse righe.
        val again = book(maxLines = 3)
        assertEquals(book.lines(), again.lines())
        again.add("riga 10")
        assertEquals(listOf("riga 8", "riga 9", "riga 10"), book(maxLines = 3).lines().map { it.substringAfter("00 ") })
        // Il file non cresce senza fine.
        assertTrue(tmp.root.resolve("registro.txt").readLines().size <= 6)
    }

    @Test
    fun `senza file - solo in memoria`() {
        val book = LogBook(null, 2, { clock }, ZoneOffset.UTC)
        book.add("a")
        book.add("b")
        book.add("c")
        assertEquals(2, book.lines().size)
    }

    @Test
    fun `niente chiavi né token, il resto resta com'è`() {
        val key = "A".repeat(42) + "E="
        val token = "x".repeat(40)
        assertEquals("chiave [nascosto]", LogBook.clean("chiave $key"))
        assertEquals("Authorization: Bearer [nascosto]", LogBook.clean("Authorization: Bearer $token"))
        val ordinary = listOf(
            "Provo via HTTPS (wss://server.example.com:8443/v1/vpn/relay)",
            "peer(3kPD…CFHI) - Handshake did not complete after 5 seconds, retrying (try 4)",
            "Collegamento via HTTPS non riuscito: failed to connect to /203.0.113.7 (port 8443) after 10000ms",
            "Riconferma: il server ha dato al telefono un altro profilo (indirizzo 10.66.0.2): salvato.",
        )
        for (line in ordinary) assertEquals(line, LogBook.clean(line))
        // Una riga su più righe (un'eccezione) resta una riga sola.
        val book = book()
        book.add("primo\nsecondo")
        assertFalse(book.lines().single().contains('\n'))
    }

    @Test
    fun `il testo da condividere`() {
        val book = book()
        book.add("Provo WireGuard in UDP (endpoint pubblico)")
        val text = book.report(header = listOf("marshmelloVPN 1.7.0"), system = listOf("peer(3kPD…CFHI) - Sending handshake initiation"))
        val app = text.indexOf("Provo WireGuard")
        val wg = text.indexOf("Sending handshake initiation")
        assertTrue(text.startsWith(LogBook.TITLE))
        assertTrue(text, text.indexOf("marshmelloVPN 1.7.0") in 0 until app)
        assertTrue(text, app in 0 until wg)
        // Anche le righe di sistema passano dalla pulizia.
        val dirty = book.report(header = emptyList(), system = listOf("key " + "B".repeat(42) + "A="))
        assertFalse(dirty.contains("B".repeat(42)))
    }
}
