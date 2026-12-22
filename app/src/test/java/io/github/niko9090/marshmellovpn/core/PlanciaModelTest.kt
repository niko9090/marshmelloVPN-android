package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class PlanciaModelTest {
    private val now: Instant = Instant.parse("2026-12-06T12:00:00Z")

    private fun devices() = listOf(
        DashboardDevice("zeta", "10.66.0.5", false, now.minusSeconds(7200), owner = "mario"),
        DashboardDevice("Fisso", "10.66.0.2", true, now.minusSeconds(30), owner = "mario"),
        DashboardDevice("Pixel 8", "10.66.0.7", false, now.minusSeconds(600), owner = "mario"),
        DashboardDevice("alfa", "10.66.0.3", true, now.minusSeconds(300), owner = "anna"),
        DashboardDevice("Vecchio", "10.66.0.9/32", false, null),
    )

    @Test
    fun `righe in ordine - in linea prima, poi per nome`() {
        val view = DashboardModel.fromDevices(devices(), now, ZoneOffset.UTC)
        assertEquals(DashboardStatus.Ok, view.status)
        assertEquals(listOf("alfa", "Fisso", "Pixel 8", "Vecchio", "zeta"), view.rows.map { it.name })
        assertEquals("In linea", view.rows[0].stateText)
        assertEquals("5 min fa", view.rows[0].lastContactText)
        assertEquals("10.66.0.9", view.rows[3].address)
        assertEquals("mai", view.rows[3].lastContactText)
        assertEquals("2 h fa", view.rows[4].lastContactText)
        assertEquals("2 di 5 PC in linea", DashboardModel.summary(view.rows))
        assertEquals(DashboardStatus.Empty, DashboardModel.fromDevices(emptyList(), now).status)
        assertEquals("", DashboardModel.summary(emptyList()))
    }

    @Test
    fun `il telefono è primo - In linea sei qui`() {
        val rows = DashboardModel.fromDevices(devices(), now, ZoneOffset.UTC).rows
        val on = PlanciaModel.withThisDevice(rows, "10.66.0.7/32", tunnelOn = true)
        assertEquals("Pixel 8", on[0].name)
        assertTrue(on[0].isThisDevice)
        assertTrue(on[0].connected)
        assertEquals("In linea · sei qui", on[0].stateText)
        assertEquals("adesso", on[0].lastContactText)
        assertEquals(listOf("Pixel 8", "alfa", "Fisso", "Vecchio", "zeta"), on.map { it.name })
        val off = PlanciaModel.withThisDevice(rows, "10.66.0.7/32", tunnelOn = false)
        assertEquals("VPN spenta", off[0].stateText)
        assertFalse(off[0].connected)
        assertEquals("10 min fa", off[0].lastContactText)
    }

    @Test
    fun `VPN non collegata - i PC in linea sul server non si raggiungono da qui`() {
        val rows = DashboardModel.fromDevices(devices(), now, ZoneOffset.UTC).rows
        val on = PlanciaModel.asSeenFromHere(rows, "10.66.0.7", VpnState.Collegata)
        assertEquals("In linea · sei qui", on[0].stateText)
        assertTrue(on.all { it.reachableFromHere })
        assertEquals("In linea", on.first { it.name == "Fisso" }.stateText)

        // tunnel acceso ma il server non risponde (Wi-Fi che blocca WireGuard)
        val muto = PlanciaModel.asSeenFromHere(rows, "10.66.0.7", VpnState.MaiRisposto)
        assertEquals("Pixel 8", muto[0].name)
        assertFalse(muto[0].connected)
        assertEquals("Non collegato: il server non risponde", muto[0].stateText)
        val fisso = muto.first { it.name == "Fisso" }
        assertTrue(fisso.connected)
        assertFalse(fisso.reachableFromHere)
        assertEquals("In linea sul server · da qui non lo raggiungi", fisso.stateText)
        assertTrue(muto.first { it.name == "zeta" }.reachableFromHere)
        assertEquals("Non in linea", muto.first { it.name == "zeta" }.stateText)

        assertEquals("VPN spenta", PlanciaModel.asSeenFromHere(rows, "10.66.0.7", VpnState.Spenta)[0].stateText)
        assertEquals("Mi collego…", PlanciaModel.asSeenFromHere(rows, "10.66.0.7", VpnState.Collegamento)[0].stateText)
        assertEquals("2 di 5 PC in linea sul server · tu non sei collegato", DashboardModel.summary(muto, connectedHere = false))
        assertEquals("3 di 5 PC in linea", DashboardModel.summary(on, connectedHere = true))
    }

    @Test
    fun `di chi è il PC e cosa si può fare`() {
        val rows = PlanciaModel.withThisDevice(DashboardModel.fromDevices(devices(), now).rows, "10.66.0.7", true)
        val me = rows.first { it.name == "Pixel 8" }
        val zeta = rows.first { it.name == "zeta" }
        val alfa = rows.first { it.name == "alfa" }
        val fisso = rows.first { it.name == "Fisso" }
        val old = rows.first { it.name == "Vecchio" }
        assertTrue(PlanciaModel.isMine(zeta, "Mario"))
        assertFalse(PlanciaModel.isMine(alfa, "mario"))
        assertFalse(PlanciaModel.isMine(old, "mario"))
        assertFalse(PlanciaModel.isMine(zeta, ""))
        assertTrue(PlanciaModel.canRemove(zeta, "10.66.0.7", "mario"))
        assertFalse(PlanciaModel.canRemove(fisso, "10.66.0.7", "mario")) // acceso
        assertFalse(PlanciaModel.canRemove(me, "10.66.0.7", "mario")) // il telefono
        assertNull(PlanciaModel.sendBlockReason(fisso, "10.66.0.7", "mario"))
        assertEquals("È questo telefono: scegli un PC della rete.", PlanciaModel.sendBlockReason(me, "10.66.0.7", "mario"))
        assertTrue(PlanciaModel.sendBlockReason(alfa, "10.66.0.7", "mario")!!.contains("dell'account «anna»"))
        // Un peer messo a mano sul server non ha proprietario: il server rifiuta i file per lui.
        assertTrue(PlanciaModel.sendBlockReason(old, "10.66.0.7", "mario")!!.startsWith("È un PC aggiunto a mano"))
    }

    @Test
    fun `ricerca per nome, indirizzo e proprietario`() {
        val rows = DashboardModel.fromDevices(devices(), now).rows
        assertEquals(listOf("Fisso"), rows.filter { DashboardModel.matches(it, "fis") }.map { it.name })
        assertEquals(listOf("zeta"), rows.filter { DashboardModel.matches(it, "0.5") }.map { it.name })
        assertEquals(listOf("alfa"), rows.filter { DashboardModel.matches(it, "ANNA") }.map { it.name })
        assertEquals(5, rows.count { DashboardModel.matches(it, " ") })
    }

    @Test
    fun `errori della plancia`() {
        assertEquals(DashboardStatus.Unreachable, DashboardModel.fromError(SyncUnreachableException("x")).status)
        assertTrue(DashboardModel.fromError(SyncUnreachableException("x", serverDown = true)).message.contains("si sta riavviando"))
        assertEquals(DashboardStatus.Unauthorized, DashboardModel.fromError(SyncServerException(401, "unauthorized", "x")).status)
        assertEquals(DashboardStatus.Unauthorized, DashboardModel.fromError(SignInRequiredException("x")).status)
        assertEquals("Il server ha risposto con un errore: guasto", DashboardModel.fromError(SyncServerException(500, "error", "guasto")).message)
    }

    @Test
    fun `nomi dei dispositivi`() {
        assertTrue(DeviceNames.isValid("Pixel 8"))
        assertTrue(DeviceNames.isValid("pc_casa.1-a"))
        assertFalse(DeviceNames.isValid(" Pixel"))
        assertFalse(DeviceNames.isValid("Città"))
        assertFalse(DeviceNames.isValid(""))
        assertFalse(DeviceNames.isValid("a".repeat(65)))
        assertEquals("PC-casa", DeviceNames.safeName("PC/casa"))
        assertEquals("PC", DeviceNames.safeName("  "))
        assertEquals("Pixel 8", DeviceNames.phoneName("Pixel 8", "Google"))
        assertEquals("SM-S918B", DeviceNames.phoneName("SM-S918B", "samsung"))
        assertEquals("Xiaomi M2", DeviceNames.phoneName("M2", "xiaomi"))
        assertEquals("Telefono Ce", DeviceNames.phoneName("Téléfono Çe", null))
        assertEquals("Telefono", DeviceNames.phoneName("", ""))
        assertEquals("moto g-5G", DeviceNames.phoneName("moto g(5G)", "motorola"))
    }

    @Test
    fun `primo nome libero per il telefono`() {
        assertEquals("Pixel 8", DeviceNames.freeName("Pixel 8", listOf("Fisso")))
        assertEquals("Pixel 8 2", DeviceNames.freeName("Pixel 8", listOf("pixel 8", "Fisso")))
        assertEquals("Pixel 8 4", DeviceNames.freeName("Pixel 8", listOf("Pixel 8", "Pixel 8 2", "PIXEL 8 3")))
        val long = "a".repeat(64)
        val free = DeviceNames.freeName(long, listOf(long))
        assertEquals("a".repeat(62) + " 2", free)
        assertTrue(DeviceNames.isValid(free))
    }

    @Test
    fun `nomi dei file lunghi - niente punto finale e niente emoji spezzate`() {
        assertEquals("a".repeat(149), FileModel.safeLocalName("a".repeat(149) + ".txt"))
        assertEquals("a".repeat(149), FileModel.safeLocalName("a".repeat(149) + "\uD83D\uDE00"))
        assertEquals(150, FileModel.safeLocalName("b".repeat(200)).length)
        assertEquals("Il file è troppo grande per il server: non è stato inviato.", FileModel.sendError(SyncServerException(413, "error", "x")))
        assertEquals(FileModel.DEVICE_UNKNOWN, FileModel.sendError(SyncServerException(400, "device_unknown", "x")))
    }

    @Test
    fun `rinomina - messaggi per codice`() {
        assertTrue(PlanciaModel.renameError("invalid_name", "", "x").startsWith("Nome non valido"))
        assertTrue(PlanciaModel.renameError("not_found", "", "x").contains("non è (più) nel tuo account"))
        assertEquals("Il nome non è cambiato: guasto", PlanciaModel.renameError("error", "guasto", "x"))
    }

    @Test
    fun `tempi in parole`() {
        assertEquals("adesso", PlanciaModel.ago(Duration.ofSeconds(3)))
        assertEquals("45 secondi fa", PlanciaModel.ago(Duration.ofSeconds(45)))
        assertEquals("1 minuto fa", PlanciaModel.ago(Duration.ofSeconds(61)))
        assertEquals("3 minuti fa", PlanciaModel.ago(Duration.ofMinutes(3)))
        assertEquals("1 ora fa", PlanciaModel.ago(Duration.ofMinutes(61)))
        assertEquals("5 giorni fa", PlanciaModel.ago(Duration.ofDays(5)))
        assertEquals("40 secondi", PlanciaModel.duration(Duration.ofSeconds(40)))
        assertEquals("1 secondo", PlanciaModel.duration(Duration.ofSeconds(1)))
        assertEquals("12 minuti", PlanciaModel.duration(Duration.ofMinutes(12)))
        assertEquals("3 ore e 5 minuti", PlanciaModel.duration(Duration.ofMinutes(185)))
        assertEquals("2 ore", PlanciaModel.duration(Duration.ofHours(2)))
        assertEquals("2 giorni e 4 ore", PlanciaModel.duration(Duration.ofHours(52)))
        assertEquals("1 giorno", PlanciaModel.duration(Duration.ofHours(24)))
        assertEquals("06/12/2026 10:00", DashboardModel.lastContactText(Instant.parse("2026-12-06T10:00:00Z"), now.plusSeconds(86400), ZoneOffset.UTC))
    }

    @Test
    fun `dimensioni in italiano`() {
        assertEquals("512 byte", FileModel.formatSize(512))
        assertEquals("1,5 KB", FileModel.formatSize(1536))
        assertEquals("2 MB", FileModel.formatSize(2L * 1024 * 1024))
        assertEquals("1,25 GB", FileModel.formatSize(1342177280L))
        // Niente più «vuole inviarti»: il file si salva da solo, e in elenco resta solo se non ci sono riuscito.
        assertEquals("«foto.jpg» (2 KB): non sono ancora riuscito a salvarlo. Riprovo da solo.", FileModel.waitingCardText("foto.jpg", 2048))
        assertEquals("«foto.jpg» inviato a Fisso.", FileModel.sentText("Fisso", "foto.jpg"))
        assertEquals("a_b_c.txt", FileModel.safeLocalName("a/b\\c.txt"))
        assertEquals("file", FileModel.safeLocalName("..."))
        assertEquals("Il file non è più disponibile sul server.", FileModel.receiveError(SyncServerException(404, "not_found", "x")))
        assertEquals("Il server non risponde: il file non è stato inviato.", FileModel.sendError(SyncUnreachableException("x")))
    }

    @Test
    fun `testi - UTF-8 senza BOM, al massimo 64 KB`() {
        assertEquals("perché", String(VpnTextMessage.encode("perché"), Charsets.UTF_8))
        assertEquals(7, VpnTextMessage.encode("perché").size)
        assertEquals("ciao", VpnTextMessage.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "ciao".toByteArray()))
        assertEquals(65536, VpnTextMessage.encode("a".repeat(65536)).size)
        try {
            VpnTextMessage.encode("a".repeat(65537))
            org.junit.Assert.fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("troppo lungo"))
        }
        try {
            VpnTextMessage.encode("  ")
            org.junit.Assert.fail()
        } catch (e: IllegalArgumentException) {
            assertEquals("Il testo è vuoto.", e.message)
        }
        assertTrue(VpnTextMessage.isTextMessage(IncomingFile("i", "f", "messaggio.MVPN.txt", 10, null)))
        assertFalse(VpnTextMessage.isTextMessage(IncomingFile("i", "f", "messaggio.mvpn.txt", 70000, null)))
        assertFalse(VpnTextMessage.isTextMessage(IncomingFile("i", "f", "nota.txt", 10, null)))
        assertEquals("messaggio.mvpn.txt", VpnTextMessage.FILE_NAME)
        assertEquals("Testo da Fisso", VpnTextMessage.title("Fisso"))
    }

    @Test
    fun `stato della VPN - facce e scritte`() {
        val started = now.minusSeconds(3725)
        val up = TunnelSnapshot(TunnelPhase.Up, "10.66.0.7", now.minusSeconds(40), 1536, 2L * 1024 * 1024, started)
        val state = PlanciaText.state(up, now)
        assertEquals(VpnState.Collegata, state)
        assertEquals(MarshmallowMood.Felice, PlanciaText.mood(state))
        assertEquals(
            "Indirizzo VPN 10.66.0.7 · ultimo contatto col server 40 secondi fa\nRicevuti 1,5 KB · inviati 2 MB · accesa da 1 ora e 2 minuti",
            PlanciaText.details(state, up, now),
        )
        assertEquals(VpnState.Spenta, PlanciaText.state(TunnelSnapshot(), now))
        assertEquals(MarshmallowMood.Addormentato, PlanciaText.mood(VpnState.Spenta))
        assertEquals(VpnState.Collegamento, PlanciaText.state(up.copy(lastHandshake = null, startedAt = now.minusSeconds(10)), now))
        assertEquals(MarshmallowMood.InAttesa, PlanciaText.mood(VpnState.Collegamento))
        assertEquals(VpnState.MaiRisposto, PlanciaText.state(up.copy(lastHandshake = null, startedAt = now.minusSeconds(31)), now))
        assertEquals(VpnState.NonRaggiungibile, PlanciaText.state(up.copy(lastHandshake = now.minusSeconds(301)), now))
        assertEquals(MarshmallowMood.Triste, PlanciaText.mood(VpnState.NonRaggiungibile))
        assertEquals("Il server della VPN non risponde da un po' (ultimo contatto 5 minuti fa): controlla la connessione a Internet.",
            PlanciaText.details(VpnState.NonRaggiungibile, up.copy(lastHandshake = now.minusSeconds(301)), now))
        assertEquals("Collega", PlanciaText.buttonText(TunnelPhase.Off))
        assertEquals("Scollega", PlanciaText.buttonText(TunnelPhase.Up))
        assertEquals("La VPN è spenta: premi «Collega» per accenderla.", PlanciaText.details(VpnState.Spenta, TunnelSnapshot(), now))
    }

    @Test
    fun `uscita da casa e aggiornamenti - testi`() {
        assertEquals("", PlanciaText.exitText(ExitState.Spenta, true))
        assertEquals("Si attiva quando la VPN è collegata.", PlanciaText.exitText(ExitState.Attiva, false))
        assertEquals("Attiva: su Internet esci dalla rete del server (di casa).", PlanciaText.exitText(ExitState.Attiva, true))
        assertEquals("Sto provando se Internet risponde passando dal server…", PlanciaText.exitText(ExitState.InVerifica, true))
        assertEquals("Scarico marshmelloVPN 1.0.1… 45%", PlanciaText.downloadingText(AppVersion(1, 0, 1), 0.456))
        assertEquals("Fatto! marshmelloVPN è aggiornata alla 1.0.1.", PlanciaText.justUpdatedText("1.0.1"))
        assertEquals("marshmelloVPN 1.0.0", PlanciaText.windowTitle("1.0.0"))
        assertEquals("È disponibile marshmelloVPN 1.0.1 (questa è la 1.0.0).", PlanciaText.updateBanner(AppVersion(1, 0, 1), "1.0.0"))
    }
}
