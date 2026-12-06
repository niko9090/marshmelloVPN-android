package io.github.niko9090.marshmellovpn.work

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle

/**
 * Un testo per gli appunti che può essere una password: Android (da 13) non ne mostra l'anteprima. Prima di Android 13
 * la chiave si scrive a mano, come consiglia la documentazione.
 */
fun sensitiveClip(label: String, text: String): ClipData = ClipData.newPlainText(label, text).apply {
    description.extras = PersistableBundle().apply {
        putBoolean(if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
    }
}
