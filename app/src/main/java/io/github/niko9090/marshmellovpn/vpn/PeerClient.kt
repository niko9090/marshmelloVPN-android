package io.github.niko9090.marshmellovpn.vpn

import io.github.niko9090.marshmellovpn.core.PeerMessage
import io.github.niko9090.marshmellovpn.core.PeerProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** Il protocollo fra PC (UDP 51830) dal lato di chi chiede: «info» e «accendi». Il telefono non risponde a nessuno. */
object PeerClient {
    /** Manda [message] al PC e aspetta la risposta con lo stesso id (null se non risponde). Bloccante. */
    fun ask(address: String, message: PeerMessage, timeoutMs: Int = 1_500, attempts: Int = 2): PeerMessage? {
        val data = PeerProtocol.encode(message)
        val target = InetSocketAddress(InetAddress.getByName(address), PeerProtocol.PORT)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val buffer = ByteArray(PeerProtocol.MAX_DATAGRAM)
            repeat(attempts) {
                socket.send(DatagramPacket(data, data.size, target))
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val reply = PeerProtocol.decode(packet.data, packet.length) ?: continue
                    if (reply.id == message.id && reply.op.equals(message.op, ignoreCase = true)) return reply
                }
            }
        }
        return null
    }

    /**
     * Pacchetti magici nella rete locale, come fa il client Windows: al broadcast della sottorete e a 255.255.255.255,
     * porte 9 e 7, tre giri. Il socket si lega alla rete Wi-Fi (non alla VPN). Restituisce quanti pacchetti sono partiti.
     */
    fun sendMagicLocally(macs: List<String>, nets: List<LocalNet>): Int {
        var sent = 0
        for (net in nets) {
            val targets = listOf(PeerProtocol.broadcast(net.address, net.prefix), "255.255.255.255").distinct()
            // Un socket che non si apre (rete appena sparita) non deve far fallire tutto: si passa alla rete dopo.
            val opened = runCatching { DatagramSocket() }.getOrNull() ?: continue
            opened.use { socket ->
                socket.broadcast = true
                runCatching { net.network.bindSocket(socket) }
                repeat(3) {
                    for (mac in macs) {
                        val packet = runCatching { PeerProtocol.magicPacket(mac) }.getOrNull() ?: continue
                        for (t in targets) for (port in intArrayOf(9, 7)) {
                            try {
                                socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(t), port))
                                sent++
                            } catch (_: Exception) {
                            }
                        }
                    }
                    Thread.sleep(150)
                }
            }
        }
        return sent
    }
}
