package io.github.niko9090.marshmellovpn.vpn

import android.content.Intent
import android.os.Build
import io.github.niko9090.marshmellovpn.BuildConfig
import io.github.niko9090.marshmellovpn.core.LogBook
import io.github.niko9090.marshmellovpn.core.VpnDefaults
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * «Condividi registro» (menu della plancia): il testo da mandare a chi aiuta, con la posta o una chat, senza adb. Dentro:
 * versione e telefono, lo stato di adesso ([TunnelManager.diagnosis]), le righe dell'app ([LogBook]) e quelle di
 * WireGuard dal registro di Android (tentativi di handshake, errori). Un'app legge dal registro di Android solo le sue
 * righe. Niente chiavi né token: tutto passa da [LogBook.clean].
 */
object LogShare {
    /** Le righe di WireGuard tenute al massimo: circa mezz'ora di tentativi di handshake. */
    private const val SYSTEM_LINES = 400

    /** Il testo completo. Bloccante (legge il registro di Android): mai sul thread principale. */
    fun report(book: LogBook, tunnel: TunnelManager): String {
        val header = listOf(
            "marshmelloVPN ${BuildConfig.VERSION_NAME} su Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
                "${Build.MANUFACTURER} ${Build.MODEL}",
            "Preparato il ${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))}",
        ) + runCatching { tunnel.diagnosis() }.getOrDefault(emptyList())
        return book.report(header, systemLines())
    }

    /** Le righe di WireGuard (GoBackend) nel registro di Android, le ultime [SYSTEM_LINES]; vuoto se non si leggono. */
    private fun systemLines(): List<String> = try {
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "time", "-s", "WireGuard/GoBackend:V", "WireGuard/GoBackend/${VpnDefaults.TUNNEL_NAME}:V",
        ).redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().useLines { all ->
            all.filter { it.isNotBlank() && !it.startsWith("---------") }.toList()
        }
        process.waitFor(5, TimeUnit.SECONDS)
        lines.takeLast(SYSTEM_LINES)
    } catch (_: Exception) {
        emptyList()
    }

    /** La scelta di Android per condividere [text] (posta, chat, «Copia»). */
    fun intent(text: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, LogBook.TITLE)
            .putExtra(Intent.EXTRA_TEXT, text),
        MENU,
    )

    const val MENU = "Condividi registro"
}
