package io.github.niko9090.marshmellovpn.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.IpText
import java.io.File

/**
 * Apre il desktop remoto verso un PC: prima il collegamento `rdp://` (app «Windows App» / Remote Desktop di Microsoft),
 * poi un file .rdp, e se non c'è nessuna app che lo apre restituisce false (si propone il Play Store).
 */
object RemoteDesktop {
    const val MICROSOFT_PACKAGE = "com.microsoft.rdc.androidx"

    fun open(context: Context, name: String, address: String): Boolean {
        // L'indirizzo arriva dal server: solo un IPv4, mai altri parametri RDP infilati nel collegamento o nel file.
        if (!IpText.isIpv4(address)) return false
        val uri = Uri.parse("rdp://full%20address=s:$address:3389")
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
        return try {
            val dir = File(context.cacheDir, "rdp").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, FileModel.safeLocalName(name) + ".rdp")
            file.writeText("full address:s:$address:3389\r\nprompt for credentials:i:1\r\n", Charsets.UTF_8)
            val content = FileProvider.getUriForFile(context, context.packageName + ".files", file)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(content, "application/x-rdp")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun openStore(context: Context) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$MICROSOFT_PACKAGE")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$MICROSOFT_PACKAGE")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: ActivityNotFoundException) {
            }
        }
    }

    const val MISSING_TEXT = "Per il desktop remoto serve l'app gratuita «Windows App» di Microsoft (si chiamava «Remote Desktop»). " +
        "Installala dal Play Store, poi torna qui e premi di nuovo «Desktop remoto»: si apre già collegata al PC."
}
