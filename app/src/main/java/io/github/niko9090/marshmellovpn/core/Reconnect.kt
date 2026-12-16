package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

/** Perché si prova a riaccendere la VPN adesso (le parole vanno nel registro). */
enum class RetryCause(val text: String) {
    /** L'ora programmata ([Reconnect.nextAt]): dalla sveglia di Android o dal timer dell'app. */
    Timer("all'ora programmata"),
    Network("la rete è cambiata"),
    Unlock("schermo sbloccato"),
    ProcessStart("app avviata"),
    Job("controllo periodico"),
    Changed("profilo cambiato"),
}

/**
 * I nuovi tentativi di riaccendere la VPN caduta, o che non si è accesa, finché l'utente la vuole: pause di 30 secondi,
 * 1, 2 e 5 minuti, poi ogni 5 minuti per sempre ([delayMs]). Lo stato di errore non è mai finale: solo «Scollega» (o il
 * permesso VPN passato a un'altra app) ferma tutto ([stop]). In più un tentativo subito a ogni cambio di rete, sblocco
 * dello schermo, avvio dell'app o giro del controllo periodico, ma non più spesso di [MIN_GAP_MS] e mai due insieme.
 * Con Tailscale spento da noi, il posto torna a lui solo dopo [TAILSCALE_AFTER_MS] di tentativi andati male.
 *
 * Le ore sono quelle di `SystemClock.elapsedRealtime()`, che conta anche il sonno del telefono: così «fra 5 minuti»
 * resta 5 minuti veri anche con lo schermo spento (la sveglia di Android sveglia l'app all'ora giusta).
 */
class Reconnect {
    private var active = false
    private var trying = false
    private var lastTryAt = Long.MIN_VALUE / 2

    /** I tentativi andati male da quando la VPN è giù (0 = la caduta stessa). */
    var failures = 0
        private set

    /** L'ora del prossimo tentativo programmato (valida solo con [isActive]). */
    var nextAt = 0L
        private set

    /** Da quando la VPN è giù senza riuscire a tornare su. */
    var downSince = 0L
        private set

    /** Ci sono tentativi programmati (la VPN è voluta e giù). */
    val isActive: Boolean
        @Synchronized get() = active

    /**
     * La VPN è caduta, o un tentativo è andato male, a [now]: il prossimo fra [delayMs]. Restituisce l'attesa, sempre
     * maggiore di zero: dopo qualsiasi numero di tentativi ce n'è sempre un altro. Con Tailscale spento da noi
     * ([tailscalePaused]) l'attesa si accorcia per arrivare giusta ai [TAILSCALE_AFTER_MS], quando il posto torna a lui.
     */
    @Synchronized
    fun failed(now: Long, tailscalePaused: Boolean = false): Long {
        if (!active) {
            active = true
            failures = 0
            downSince = now
        } else {
            failures++
        }
        var wait = delayMs(failures)
        if (tailscalePaused) {
            val untilTailscale = downSince + TAILSCALE_AFTER_MS - now
            if (untilTailscale in 1 until wait) wait = untilTailscale
        }
        nextAt = now + wait
        return wait
    }

    /** Collegata, o spenta dall'utente: niente più tentativi. */
    @Synchronized
    fun stop() {
        active = false
        failures = 0
    }

    /**
     * Si può provare adesso ([now]) per [cause]? Se sì il tentativo comincia e va chiuso con [done]. All'ora programmata
     * solo con i tentativi attivi; per gli altri motivi anche senza (per esempio all'avvio dell'app con la VPN voluta),
     * ma non entro [MIN_GAP_MS] dall'ultimo. Mai due tentativi insieme.
     */
    @Synchronized
    fun begin(cause: RetryCause, now: Long): Boolean {
        if (trying) return false
        val ok = when (cause) {
            RetryCause.Timer -> active && now >= nextAt - SLACK_MS
            else -> now - lastTryAt >= MIN_GAP_MS
        }
        if (ok) {
            trying = true
            lastTryAt = now
        }
        return ok
    }

    /**
     * Quanto manca perché un tentativo «subito» per [cause] sia permesso: 0 se si può già, o se non serve aspettare
     * (all'ora programmata, o con un tentativo già in corso, che basta).
     */
    @Synchronized
    fun gapLeft(cause: RetryCause, now: Long): Long =
        if (cause == RetryCause.Timer || trying) 0 else (lastTryAt + MIN_GAP_MS - now).coerceAtLeast(0)

    /** Il tentativo cominciato con [begin] è finito (riuscito o no). */
    @Synchronized
    fun done() {
        trying = false
    }

    /**
     * Un'accensione fuori da [begin] (per esempio «Collega»), o la caduta stessa: i motivi «subito» aspettano
     * [MIN_GAP_MS] da qui (la rete che cambia perché il nostro tunnel è appena caduto non conta come una rete nuova).
     */
    @Synchronized
    fun attempted(now: Long) {
        lastTryAt = now
    }

    /** Con Tailscale spento da noi ([tailscalePaused]): la VPN è giù da [TAILSCALE_AFTER_MS] e il posto torna a lui. */
    @Synchronized
    fun tailscaleDue(tailscalePaused: Boolean, now: Long): Boolean =
        tailscalePaused && active && now - downSince >= TAILSCALE_AFTER_MS

    companion object {
        /** Le prime pause, poi [EVERY_MS] per sempre. */
        val STEPS_MS = listOf(30_000L, 60_000L, 120_000L, 300_000L)
        const val EVERY_MS = 300_000L

        /** I tentativi «subito» (rete, sblocco, avvio) non più spesso di così. */
        const val MIN_GAP_MS = 15_000L

        /** Un timer che arriva poco prima dell'ora vale lo stesso. */
        const val SLACK_MS = 1_000L

        /** Dopo così tanti minuti di tentativi andati male il posto torna a Tailscale (se l'avevamo spento noi). */
        const val TAILSCALE_AFTER_MS = 600_000L

        /** La pausa dopo [failures] tentativi andati male: 30 s, 1, 2, 5 minuti, poi 5 minuti per sempre. */
        fun delayMs(failures: Int): Long = STEPS_MS.getOrElse(failures.coerceAtLeast(0)) { EVERY_MS }

        /** Un cambio di rete con la VPN voluta ma giù: si prova subito a riaccenderla. */
        fun retryOnNetworkChange(isUp: Boolean, wanted: Boolean): Boolean = wanted && !isUp
    }
}

/** La chiave privata del telefono: non c'è, c'è ma adesso non si legge (Keystore di Android), oppure eccola. */
sealed class KeyRead {
    /** Nessuna chiave salvata: il telefono non è registrato. */
    data object Missing : KeyRead()

    /** La chiave c'è ma il Keystore adesso non la decifra: un errore che di solito passa, si riprova. */
    data object Unreadable : KeyRead()

    data class Ok(val key: String) : KeyRead()

    companion object {
        /** Da quello che è salvato ([stored]) e dalla decifratura, che può lanciare un'eccezione. */
        fun from(stored: String?, decrypt: (String) -> String?): KeyRead {
            if (stored.isNullOrEmpty()) return Missing
            val key = try {
                decrypt(stored)
            } catch (e: Exception) {
                null
            }
            return if (key.isNullOrBlank()) Unreadable else Ok(key)
        }
    }
}

/** I giri dei cicli del tunnel: uno andato male si scrive nel registro e il ciclo continua. */
object Rounds {
    /** Esegue [block]; un'eccezione va a [onError] e restituisce null. L'annullamento passa (il ciclo si ferma). */
    suspend fun <T> guarded(onError: (Throwable) -> Unit, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching { onError(e) }
        null
    }

    /** Per lo scope del tunnel: un'eccezione non prevista finisce nel registro invece di chiudere l'app. */
    fun handler(onError: (Throwable) -> Unit): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, e -> runCatching { onError(e) } }
}
