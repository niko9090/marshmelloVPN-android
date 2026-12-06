package io.github.niko9090.marshmellovpn.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import io.github.niko9090.marshmellovpn.MarshmelloApp

/**
 * Il risultato dell'installazione di un aggiornamento. Non apre finestre (da dietro Android le scarta): passa la
 * finestra di conferma a [UpdateManager], che la fa aprire dall'activity in primo piano. Non esportato.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val graph = (context.applicationContext as MarshmelloApp).graph
        val confirm = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            null
        }
        graph.updates.onInstallResult(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), confirm)
    }

    companion object {
        const val ACTION = "io.github.niko9090.marshmellovpn.ESITO_INSTALLAZIONE"
    }
}
