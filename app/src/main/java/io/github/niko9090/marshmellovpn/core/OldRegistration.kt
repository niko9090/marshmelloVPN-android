package io.github.niko9090.marshmellovpn.core

/**
 * Lo stesso account importato di nuovo con un altro nome del telefono: la registrazione nuova c'è, quella vecchia
 * resterebbe nell'account come un dispositivo fantasma che non si collega mai. Si toglie con la sessione nuova (stesso
 * account). Con lo stesso nome (maiuscole comprese o no) il server ha solo sostituito la chiave: non c'è niente da togliere.
 */
object OldRegistration {
    fun warning(oldName: String, reason: String): String =
        "La vecchia registrazione «$oldName» del telefono è rimasta nell'account (${reason.removeSuffix(".")}): toglila da un PC."

    /** Restituisce null se va (anche con 404: era già sparita), altrimenti l'avviso da mostrare. */
    fun removeAfterRename(session: AccountSession, oldName: String?, newName: String): String? {
        if (oldName.isNullOrBlank() || oldName.equals(newName, ignoreCase = true)) return null
        return try {
            session.call { c, t -> c.deleteDevice(t, oldName) }
            null
        } catch (e: SyncServerException) {
            if (e.status == 404) null else warning(oldName, SyncErrorText.explain(e))
        } catch (e: Exception) {
            warning(oldName, SyncErrorText.explain(e))
        }
    }
}
