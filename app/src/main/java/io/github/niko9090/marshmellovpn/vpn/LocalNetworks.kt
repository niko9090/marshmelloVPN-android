package io.github.niko9090.marshmellovpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Process
import io.github.niko9090.marshmellovpn.core.IpText
import io.github.niko9090.marshmellovpn.core.PeerNetwork
import io.github.niko9090.marshmellovpn.core.PeerProtocol
import io.github.niko9090.marshmellovpn.core.ServerAddress
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Una rete locale del telefono (Wi-Fi o cavo): indirizzo, lunghezza del prefisso e router. */
data class LocalNet(val network: Network, val address: String, val prefix: Int, val gateway: String) {
    val subnet: String get() = PeerProtocol.network(address, prefix) + "/" + prefix

    /** Come la descrive il protocollo fra PC (Android non dice l'indirizzo fisico del router). */
    fun toPeerNetwork(): PeerNetwork = PeerNetwork(PeerProtocol.networkId(subnet, gateway, null), subnet, gateway)
}

/**
 * Le reti del telefono che non sono VPN, seguite con un callback di [ConnectivityManager]: servono per scegliere
 * l'endpoint di casa, per accendere un PC nella stessa rete e per sapere quando la rete cambia.
 */
class LocalNetworks(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val links = ConcurrentHashMap<Network, LinkProperties>()
    private val localTransport = ConcurrentHashMap<Network, Boolean>()
    private val internet = ConcurrentHashMap<Network, Boolean>()
    private val validated = ConcurrentHashMap<Network, Boolean>()
    private val listeners = mutableListOf<() -> Unit>()
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val local = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            internet[network] = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            validated[network] = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (localTransport.put(network, local) != local) changed()
        }

        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            val old = links.put(network, lp)
            if (old?.linkAddresses != lp.linkAddresses || old?.routes != lp.routes) changed()
        }

        override fun onLost(network: Network) {
            links.remove(network)
            localTransport.remove(network)
            internet.remove(network)
            validated.remove(network)
            changed()
        }
    }

    /** Comincia a seguire le reti (una volta sola, per tutta la vita del processo). */
    @Synchronized
    fun start() {
        if (registered) return
        registered = true
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: RuntimeException) {
            registered = false
        }
    }

    fun addListener(listener: () -> Unit) = synchronized(listeners) { listeners.add(listener) }

    private fun changed() {
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach { runCatching { it() } }
    }

    /** Le reti Wi-Fi o via cavo con un indirizzo IPv4. */
    fun current(): List<LocalNet> {
        val result = mutableListOf<LocalNet>()
        for ((network, lp) in links) {
            if (localTransport[network] != true) continue
            val gateway = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress ?: ""
            for (la in lp.linkAddresses) {
                val a = la.address as? Inet4Address ?: continue
                if (a.isLoopbackAddress || a.isLinkLocalAddress) continue
                val text = a.hostAddress ?: continue
                if (!IpText.isIpv4(text)) continue
                result.add(LocalNet(network, text, la.prefixLength, gateway))
            }
        }
        return result
    }

    fun addresses(): List<String> = current().map { it.address }

    /**
     * Tutti gli indirizzi di [host] dalla prima rete vera che risponde (prima Wi-Fi e cavo, poi i dati mobili, per ultimo
     * il DNS di sistema), gli IPv4 per primi, senza 0.0.0.0 e 127.x ([ServerAddress.usable]); vuoto se nessuna risponde.
     * Per il client del relay, quando il nome non è già risolto. Bloccante.
     */
    fun lookupAll(host: String): List<InetAddress> {
        for (lookup in lookups()) {
            // 0.0.0.0 e 127.x (DNS che bloccano) valgono come «non risolto»: il ponte del relay non parte mai lì.
            val found = runCatching { lookup(host) }.getOrNull().orEmpty().filter { ServerAddress.usable(host, it) }
            if (found.isNotEmpty()) return found.sortedByDescending { it is Inet4Address }
        }
        return emptyList()
    }

    /**
     * La rete vera per le richieste che non devono entrare nel tunnel (la riconferma del profilo): una con Internet,
     * prima quelle che Android ha già verificato, poi Wi-Fi e cavo prima dei dati mobili; null se il telefono non ne ha.
     */
    fun internetNetwork(): Network? = links.keys.filter { internet[it] == true }
        .sortedWith(compareByDescending<Network> { validated[it] == true }.thenByDescending { localTransport[it] == true })
        .firstOrNull()

    /**
     * Gli IPv4 di [host] dal DNS delle reti vere con Internet (Wi-Fi, cavo, dati mobili), chiesti a tutte insieme, al
     * massimo [ServerAddress.NETWORK_TIMEOUT_MS]. Mai il DNS del processo: con la VPN su può passare dal tunnel. Per il
     * nome del server della VPN ([ServerAddress]). Bloccante.
     */
    fun ipv4OnRealNetworks(host: String): List<String> {
        val nets = links.keys.filter { internet[it] == true }.sortedByDescending { localTransport[it] == true }
        return ServerAddress.firstOf(
            nets.map { network ->
                {
                    network.getAllByName(host).filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
                        .filter { ServerAddress.usable(host, it) }
                }
            },
            ServerAddress.NETWORK_TIMEOUT_MS,
        )
    }

    /** Il client per il DNS-over-HTTPS, con le connessioni sulla rete vera ([internetNetwork]); null senza rete. */
    fun dohClient(): OkHttpClient? = internetNetwork()?.let { dohBase.newBuilder().socketFactory(it.socketFactory).build() }

    private val dohBase: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(DOH_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DOH_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /** Le ricerche DNS in ordine: le reti con Internet (prima Wi-Fi e cavo, poi i dati mobili), poi il sistema. */
    private fun lookups(): List<(String) -> List<InetAddress>> {
        val nets = links.keys.filter { internet[it] == true }.sortedByDescending { localTransport[it] == true }
        return nets.map { network -> { name: String -> network.getAllByName(name).toList() } } + { name: String -> InetAddress.getAllByName(name).toList() }
    }

    /**
     * C'è una VPN accesa che non è la nostra (da Android 11 si riconosce la nostra dal proprietario della rete; prima
     * vale qualsiasi VPN). Non ha effetti, al contrario di `VpnService.prepare`, che con il permesso già dato toglie il
     * posto all'altra VPN.
     */
    @Suppress("DEPRECATION")
    fun otherVpnActive(): Boolean = runCatching {
        cm.allNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || caps.ownerUid != Process.myUid())
        }
    }.getOrDefault(false)

    fun peerNetworks(): List<PeerNetwork> = current().filter { it.gateway.isNotEmpty() }.map { it.toPeerNetwork() }

    private companion object {
        const val DOH_SECONDS = 3L
    }
}
