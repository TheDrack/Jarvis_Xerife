package com.thedrack.jarvismobile

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Canal rápido do controle interno (migração 31/12/2026): porte
 * do UdpChannel.java do Remote. Cada comando é um datagrama UDP
 * direto ao projetor (porta 18766), fire-and-forget: sem conexão
 * Bluetooth para esperar, sem handshake TCP por botão. Discreto
 * vai duplicado com o mesmo seq (o Launcher dedupe sid+seq,
 * execução exatamente uma vez); movimento é latest-wins, uma vez
 * só. Lanes separadas botão × movimento: flood de touchpad/laser
 * nunca atrasa a próxima tecla. O ACK "OK <seq>" mede a latência
 * botão->recebimento autenticado; nada bloqueia nele e ele NÃO é
 * pós-condição de injeção (o Launcher ack antes de injetar) — a
 * UI declara recebimento + ms, sem mentir sucesso.
 *
 * Exige a credencial da função `remote` (escopo remote) ou o
 * token do dono; a credencial DOT (navigate) é recusada em
 * silêncio pelo Launcher neste canal, por isso quem chama só usa
 * o caminho rápido com o pareamento do controle e mantém o HTTP
 * com pós-condição como caminho declarado sem ele.
 */
object MobileUdpChannel {
    private val sid: String =
        (System.nanoTime() and 0xffffffffL).toString(16)
    private val seq = AtomicLong()
    private var socket: DatagramSocket? = null
    private val txButton = Executors.newSingleThreadExecutor()
    private val txMove = Executors.newSingleThreadExecutor()

    /** seq -> (instante do envio, callback de ACK com ms). */
    private val pendingAcks =
        ConcurrentHashMap<Long, Pair<Long, (Long, Boolean, String) -> Unit>>()

    @Volatile
    var lastAckMs: Long = 0L
        private set

    @Volatile
    var sentCount: Long = 0L
        private set

    @Synchronized
    private fun socket(): DatagramSocket {
        val current = socket
        if (current != null && !current.isClosed) return current
        val created = DatagramSocket()
        created.soTimeout = 0
        socket = created
        val rx = Thread {
            val buffer = ByteArray(128)
            while (!created.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    created.receive(packet)
                    val message = String(
                        packet.data, 0, packet.length, Charsets.UTF_8
                    )
                    val result = FastChannel.parseResult(message)
                    if (result != null) {
                        lastAckMs = System.currentTimeMillis()
                        pendingAcks.remove(result.seq)?.let { (sentAt, cb) ->
                            cb(
                                System.currentTimeMillis() - sentAt,
                                result.ok, result.error
                            )
                        }
                    }
                } catch (_: Exception) {
                    if (created.isClosed) return@Thread
                }
            }
        }
        rx.isDaemon = true
        rx.name = "jarvis-mobile-udp-rx"
        rx.start()
        return created
    }

    /**
     * Envia sem bloquear a UI. [onAck] recebe a latência em ms
     * quando o ACK chegar; se não chegar, quem chama decide pelo
     * timeout (redescoberta de IP só na falha, sem reexecutar no
     * mesmo endereço). Devolve o seq usado.
     */
    fun send(
        ip: String,
        token: String,
        payloadJson: String,
        onAck: ((Long, Boolean, String) -> Unit)? = null
    ): Long {
        val mySeq = seq.incrementAndGet()
        val action = runCatching { JSONObject(payloadJson) }
            .getOrNull()?.optString("action").orEmpty()
        val move = FastChannel.isMoveAction(action)
        if (onAck != null) {
            pendingAcks[mySeq] = System.currentTimeMillis() to onAck
            // Limpeza preguiçosa: ACK que nunca veio não vaza memória.
            if (pendingAcks.size > 64) {
                val cutoff = System.currentTimeMillis() - 5_000
                pendingAcks.entries.removeIf { it.value.first < cutoff }
            }
        }
        val lane = if (move) txMove else txButton
        lane.execute {
            try {
                val datagram = FastChannel.buildDatagram(
                    payloadJson, token, sid, mySeq
                )
                val bytes = datagram.toByteArray(Charsets.UTF_8)
                val host = ip.trim().ifEmpty { return@execute }
                val packet = DatagramPacket(
                    bytes, bytes.size,
                    InetAddress.getByName(host), FastChannel.UDP_PORT
                )
                socket().send(packet)
                sentCount++
                if (!move) {
                    // Duplicado costas-com-costas, sem sleep: protege
                    // contra datagrama perdido sem atrasar o próximo.
                    socket().send(packet)
                    sentCount++
                }
            } catch (_: Throwable) {
                // Falha de envio vira ausência de ACK; quem chama
                // declara pelo timeout, nunca finge que foi.
            }
        }
        return mySeq
    }

    /** ACK chegou para este seq? (para o timeout de quem chama) */
    fun ackPending(seq: Long): Boolean = pendingAcks.containsKey(seq)

    fun forgetAck(seq: Long) {
        pendingAcks.remove(seq)
    }
}
