package io.github.niko9090.marshmellovpn.work

import android.Manifest
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.niko9090.marshmellovpn.MainActivity
import io.github.niko9090.marshmellovpn.R
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.IncomingFile
import io.github.niko9090.marshmellovpn.core.TransferText
import io.github.niko9090.marshmellovpn.core.TransferView
import io.github.niko9090.marshmellovpn.core.VpnTextMessage
import io.github.niko9090.marshmellovpn.data.PendingFile
import io.github.niko9090.marshmellovpn.data.PendingText

/** Le notifiche dell'app: file e testi in arrivo, PC che si accendono o si spengono, VPN, aggiornamenti. */
class Notifications(private val context: Context, private val token: () -> String) {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannels() {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CH_INCOMING, "File e testi in arrivo", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Quando un PC ti manda un file o un testo."
                },
                NotificationChannel(CH_PRESENCE, "PC che si accendono o si spengono", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Per i PC con «Avvisami quando si accende o si spegne»."
                },
                NotificationChannel(CH_VPN, "VPN", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Quando la VPN non riesce ad accendersi da sola."
                },
                NotificationChannel(CH_UPDATES, "Aggiornamenti", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Quando è pronta una nuova versione di marshmelloVPN."
                },
                NotificationChannel(CH_TRANSFERS, "Trasferimenti di file", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "L'avanzamento dei file che stai inviando o ricevendo, con Pausa e Riprendi."
                },
            ),
        )
    }

    private fun allowed(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun base(channel: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_marshmallow)
        .setColor(0xFFE0789A.toInt())
        .setAutoCancel(true)

    private fun activity(action: String, id: String? = null, request: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (id != null) intent.putExtra(EXTRA_ID, id)
        // Solo le notifiche dell'app conoscono il gettone: un'altra app non può far accettare un file al posto nostro.
        intent.putExtra(EXTRA_TOKEN, token())
        return PendingIntent.getActivity(context, request, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun broadcast(action: String, id: String, request: Int): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(action).putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(context, request, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun post(id: Int, builder: NotificationCompat.Builder) {
        if (!allowed()) return
        try {
            manager.notify(id, builder.build())
        } catch (_: SecurityException) {
        }
    }

    fun incomingFile(f: PendingFile) {
        val nid = fileId(f.id)
        val file = IncomingFile(f.id, f.from, f.fileName, f.size, null)
        post(
            nid,
            base(CH_INCOMING)
                .setContentTitle(FileModel.promptTitle(file))
                .setContentText(FileModel.promptText(file))
                .setStyle(NotificationCompat.BigTextStyle().bigText(FileModel.promptText(file)))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(activity(ACTION_SHOW_FILE, f.id, nid))
                .addAction(0, "Accetta", activity(ACTION_ACCEPT_FILE, f.id, nid + 1))
                .addAction(0, "Rifiuta", broadcast(ACTION_REJECT_FILE, f.id, nid + 2)),
        )
    }

    /** Un file arrivato e già salvato da solo: toccando la notifica si apre «Download». */
    fun fileReceived(f: PendingFile, where: String) {
        val nid = fileId(f.id)
        val text = FileModel.savedText(where)
        val downloads = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        post(
            nid,
            base(CH_INCOMING)
                .setContentTitle(FileModel.receivedTitle(f.from))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(PendingIntent.getActivity(context, nid, downloads, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)),
        )
    }

    /** Il salvataggio automatico non è riuscito nemmeno riprovando: il file aspetta, con «Riprova» e «Rifiuta». */
    fun fileWaiting(f: PendingFile, why: String) {
        val nid = fileId(f.id)
        val text = FileModel.waitingText(f.fileName, why)
        post(
            nid,
            base(CH_INCOMING)
                .setContentTitle(FileModel.waitingTitle(f.from))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(activity(ACTION_SHOW_FILE, f.id, nid))
                .addAction(0, "Riprova", activity(ACTION_ACCEPT_FILE, f.id, nid + 1))
                .addAction(0, "Rifiuta", broadcast(ACTION_REJECT_FILE, f.id, nid + 2)),
        )
    }

    fun cancelFile(id: String) = manager.cancel(fileId(id))

    /**
     * La notifica dei trasferimenti di file: il trasferimento (o quanti sono), la barra, la velocità e il tempo che
     * manca, con «Pausa» se qualcosa viaggia e «Riprendi» se qualcosa è fermo. [ongoing]: quella del servizio in primo
     * piano, che non si toglie col dito.
     */
    fun transfersNotification(list: List<TransferView>, ongoing: Boolean): Notification {
        val active = list.filter { !it.paused }
        val shown = active.firstOrNull() ?: list.firstOrNull()
        val text = shown?.let { (if (list.size > 1) TransferText.title(it) + ": " else "") + TransferText.line(it) } ?: ""
        val builder = base(CH_TRANSFERS)
            .setContentTitle(if (list.isEmpty()) TransferText.TITLE else TransferText.notificationTitle(list))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setContentIntent(activity(Intent.ACTION_MAIN, null, ID_TRANSFERS))
        val counted = active.ifEmpty { list }
        val size = counted.sumOf { it.size.coerceAtLeast(0) }
        val done = counted.sumOf { it.done }
        if (active.isNotEmpty()) {
            val unknown = counted.any { it.size < 0 }
            builder.setProgress(100, if (size > 0) ((done * 100) / size).toInt().coerceIn(0, 100) else 0, unknown || size <= 0)
        }
        if (active.any { it.canPause }) builder.addAction(0, TransferText.PAUSE, broadcast(ACTION_PAUSE_TRANSFERS, "", ID_TRANSFERS + 1))
        if (list.any { it.paused }) builder.addAction(0, TransferText.RESUME, broadcast(ACTION_RESUME_TRANSFERS, "", ID_TRANSFERS + 2))
        return builder.build()
    }

    fun postTransfers(list: List<TransferView>, ongoing: Boolean) {
        if (!allowed()) return
        try {
            manager.notify(ID_TRANSFERS, transfersNotification(list, ongoing))
        } catch (_: SecurityException) {
        }
    }

    fun cancelTransfers() = manager.cancel(ID_TRANSFERS)

    /** Un testo arrivato: toccando la notifica si apre la chat «Messaggi ricevuti»; «Copia» lo copia e lo lascia lì. */
    fun incomingText(t: PendingText) {
        val nid = textId(t.id)
        post(
            nid,
            base(CH_INCOMING)
                .setContentTitle(VpnTextMessage.title(t.from))
                .setContentText(t.text.take(200))
                .setStyle(NotificationCompat.BigTextStyle().bigText(t.text.take(2_000)))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(activity(ACTION_SHOW_TEXT, t.id, nid))
                .addAction(0, "Copia", broadcast(ACTION_COPY_TEXT, t.id, nid + 1)),
        )
    }

    fun cancelText(id: String) = manager.cancel(textId(id))

    fun presence(title: String, text: String) {
        post(
            ID_PRESENCE,
            base(CH_PRESENCE).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(activity(Intent.ACTION_MAIN, null, ID_PRESENCE)),
        )
    }

    fun vpnProblem(text: String) {
        post(
            ID_VPN,
            base(CH_VPN).setContentTitle("Problema con la VPN").setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(activity(Intent.ACTION_MAIN, null, ID_VPN)),
        )
    }

    /** La VPN si è collegata: il problema di prima non vale più. */
    fun cancelVpnProblem() = manager.cancel(ID_VPN)

    /** L'uscita da casa resta accesa ma non raggiunge Internet (N6): una sola notifica, tolta quando torna. */
    fun exitProblem(text: String) {
        post(
            ID_EXIT,
            base(CH_VPN).setContentTitle("Uscita da casa").setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setContentIntent(activity(Intent.ACTION_MAIN, null, ID_EXIT)),
        )
    }

    fun cancelExitProblem() = manager.cancel(ID_EXIT)

    fun signInNeeded(reason: String?) {
        val text = (reason ?: "Il server ha rifiutato la password salvata.") + " Apri marshmelloVPN e accedi di nuovo."
        post(
            ID_SIGN_IN,
            base(CH_VPN).setContentTitle("Serve di nuovo l'accesso").setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(activity(Intent.ACTION_MAIN, null, ID_SIGN_IN)),
        )
    }

    fun cancelSignInNeeded() = manager.cancel(ID_SIGN_IN)

    /** L'aggiornamento è scaricato e verificato ma l'app era dietro: tocca la notifica per la conferma di Android. */
    fun updateReady(version: String) {
        val text = "marshmelloVPN $version è scaricata e verificata."
        post(
            ID_UPDATE,
            base(CH_UPDATES).setContentTitle("Aggiornamento pronto: tocca per installare").setContentText(text)
                .setContentIntent(activity(ACTION_INSTALL_UPDATE, null, ID_UPDATE)),
        )
    }

    fun cancelUpdateReady() = manager.cancel(ID_UPDATE)

    private fun fileId(id: String) = 10_000 + (id.hashCode() and 0x3FFF) * 4
    private fun textId(id: String) = 100_000 + (id.hashCode() and 0x3FFF) * 4

    companion object {
        const val CH_INCOMING = "arrivi"
        const val CH_PRESENCE = "pc"
        const val CH_VPN = "vpn"
        const val CH_UPDATES = "aggiornamenti"
        const val CH_TRANSFERS = "trasferimenti"

        const val EXTRA_ID = "io.github.niko9090.marshmellovpn.ID"
        const val ACTION_SHOW_FILE = "io.github.niko9090.marshmellovpn.MOSTRA_FILE"
        const val ACTION_ACCEPT_FILE = "io.github.niko9090.marshmellovpn.ACCETTA_FILE"
        const val ACTION_REJECT_FILE = "io.github.niko9090.marshmellovpn.RIFIUTA_FILE"
        const val ACTION_SHOW_TEXT = "io.github.niko9090.marshmellovpn.MOSTRA_TESTO"
        const val ACTION_COPY_TEXT = "io.github.niko9090.marshmellovpn.COPIA_TESTO"
        const val ACTION_INSTALL_UPDATE = "io.github.niko9090.marshmellovpn.INSTALLA_AGGIORNAMENTO"
        const val ACTION_PAUSE_TRANSFERS = "io.github.niko9090.marshmellovpn.PAUSA_TRASFERIMENTI"
        const val ACTION_RESUME_TRANSFERS = "io.github.niko9090.marshmellovpn.RIPRENDI_TRASFERIMENTI"
        const val EXTRA_TOKEN = "io.github.niko9090.marshmellovpn.GETTONE"

        private const val ID_PRESENCE = 3
        private const val ID_VPN = 4
        private const val ID_SIGN_IN = 6
        private const val ID_UPDATE = 7
        private const val ID_EXIT = 8
        const val ID_TRANSFERS = 9
    }
}
