package com.rodrig20.isodroid.network

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * WS-Discovery (WSD) responder: makes this device show up in the Windows "Network" folder.
 *
 * Windows 10/11 no longer browses with NetBIOS/SMB1, it listens for WSD announcements on
 * 239.255.255.250:3702 and then asks the announcing device for its metadata over HTTP
 * (WS-Transfer Get, port 5357). This class implements both halves for one "computer":
 *  - UDP: Hello on start (and every [ANNOUNCE_INTERVAL_MS]), Bye on stop, ProbeMatches/ResolveMatches
 *    as unicast answers to Probe/Resolve.
 *  - TCP: a tiny HTTP endpoint answering Get with the metadata saying "I am a Computer named X".
 * Opening the entry in Explorer then lists the SMB shares of that host.
 *
 * Explorer then opens \\NAME, which Windows must resolve to an IP first. The phone answers no name
 * protocol by itself, so this class also runs a small LLMNR responder (UDP 5355, name -> IPv4).
 *
 * Plain java.net only (no Android classes), IPv4 only.
 */
class WsDiscovery(
    hostName: String,
    deviceUuid: String,
    private val workgroup: String = "WORKGROUP",
    private val multicastPort: Int = WSD_PORT,
    private val httpPort: Int = HTTP_PORT,
    private val llmnrPort: Int = LLMNR_PORT,
    private val includeLoopback: Boolean = false,
    private val log: (String) -> Unit = {}
) {
    private val name = sanitizeHostName(hostName)
    private val endpointUrn = "urn:uuid:$deviceUuid"
    private val instanceId = System.currentTimeMillis() / 1000
    private val sequenceUrn = "urn:uuid:${UUID.randomUUID()}"
    private val messageNumber = AtomicInteger(0)

    @Volatile private var running = false
    private var recvSocket: MulticastSocket? = null
    private var sendSocket: MulticastSocket? = null
    private var httpServer: ServerSocket? = null
    private var llmnrSocket: MulticastSocket? = null
    private var announceThread: Thread? = null
    private val joined = HashSet<String>()
    private val sendLock = Any()

    /** One usable IPv4 interface: where to join the group and which address to advertise. */
    private class Iface(val nif: NetworkInterface, val addr: Inet4Address, val prefix: Int)

    @Synchronized
    fun start() {
        if (running) return
        running = true
        try {
            val recv = MulticastSocket(null as SocketAddress?)
            recv.reuseAddress = true
            recv.bind(InetSocketAddress(multicastPort))
            recvSocket = recv
            val send = MulticastSocket(null as SocketAddress?)
            send.reuseAddress = true
            send.bind(InetSocketAddress(0))
            send.timeToLive = 1
            sendSocket = send
            val http = ServerSocket()
            http.reuseAddress = true
            http.bind(InetSocketAddress(httpPort))
            httpServer = http
        } catch (e: Exception) {
            log("wsd: cannot open sockets: ${e.message}")
            stop()
            throw e
        }
        // Name resolution is best effort: without it the entry still shows up, only opening it fails.
        try {
            val l = MulticastSocket(null as SocketAddress?)
            l.reuseAddress = true
            l.bind(InetSocketAddress(llmnrPort))
            llmnrSocket = l
            daemon("llmnr-recv") { llmnrLoop() }
        } catch (e: Exception) {
            log("llmnr: unavailable: ${e.message}")
        }
        daemon("wsd-recv") { receiveLoop() }
        daemon("wsd-http") { httpLoop() }
        announceThread = daemon("wsd-announce") {
            while (running) {
                try {
                    joinNewInterfaces()
                    sendHello()
                    Thread.sleep(2_000)
                    if (running) sendHello() // UDP is lossy: say it twice
                    Thread.sleep(ANNOUNCE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    log("wsd: announce failed: ${e.message}")
                }
            }
        }
        log("wsd: announcing \"$name\" ($endpointUrn)")
    }

    @Synchronized
    fun stop() {
        val wasRunning = running
        running = false
        announceThread?.interrupt()
        announceThread = null
        if (wasRunning) {
            try { sendBye() } catch (_: Exception) {}
        }
        try { recvSocket?.close() } catch (_: Exception) {}
        try { sendSocket?.close() } catch (_: Exception) {}
        try { httpServer?.close() } catch (_: Exception) {}
        try { llmnrSocket?.close() } catch (_: Exception) {}
        llmnrSocket = null
        recvSocket = null
        sendSocket = null
        httpServer = null
        joined.clear()
        if (wasRunning) log("wsd: stopped")
    }

    // ---- network plumbing -------------------------------------------------------------

    private fun daemon(threadName: String, block: () -> Unit): Thread =
        Thread(block, threadName).also { it.isDaemon = true; it.start() }

    private fun interfaces(): List<Iface> {
        val out = ArrayList<Iface>()
        val all = try { NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        for (nif in all) {
            try {
                if (!nif.isUp) continue
                if (nif.isLoopback && !includeLoopback) continue
                if (!includeLoopback && SKIP_PREFIXES.any { nif.name.startsWith(it) }) continue
                for (ia in nif.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && !a.isLinkLocalAddress) {
                        out.add(Iface(nif, a, ia.networkPrefixLength.toInt()))
                    }
                }
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun joinNewInterfaces() {
        val sock = recvSocket ?: return
        val group = InetSocketAddress(InetAddress.getByName(GROUP), multicastPort)
        val llmnrGroup = InetSocketAddress(InetAddress.getByName(LLMNR_GROUP), llmnrPort)
        for (i in interfaces()) {
            if (!joined.add(i.nif.name)) continue
            try {
                sock.joinGroup(group, i.nif)
                log("wsd: joined group on ${i.nif.name} (${i.addr.hostAddress})")
            } catch (e: Exception) {
                joined.remove(i.nif.name)
                log("wsd: join failed on ${i.nif.name}: ${e.message}")
            }
            try {
                llmnrSocket?.joinGroup(llmnrGroup, i.nif)
            } catch (e: Exception) {
                log("llmnr: join failed on ${i.nif.name}: ${e.message}")
            }
        }
    }

    private fun sendMulticast(build: (Iface) -> String) {
        val sock = sendSocket ?: return
        val group = InetAddress.getByName(GROUP)
        synchronized(sendLock) {
            for (i in interfaces()) {
                try {
                    sock.networkInterface = i.nif
                    val data = build(i).toByteArray(Charsets.UTF_8)
                    sock.send(DatagramPacket(data, data.size, group, multicastPort))
                } catch (e: Exception) {
                    log("wsd: multicast send failed on ${i.nif.name}: ${e.message}")
                }
            }
        }
    }

    private fun sendHello() = sendMulticast { hello(it) }

    private fun sendBye() = sendMulticast { bye() }

    private fun receiveLoop() {
        val sock = recvSocket ?: return
        val buf = ByteArray(65_535)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                sock.receive(p)
                val text = String(p.data, p.offset, p.length, Charsets.UTF_8)
                val from = InetSocketAddress(p.address, p.port)
                try {
                    handleDatagram(text, from)
                } catch (e: Exception) {
                    log("wsd: bad datagram from $from: ${e.message}")
                }
            } catch (_: Exception) {
                if (!running) return
            }
        }
    }

    internal fun handleDatagram(xml: String, from: InetSocketAddress) {
        val action = tags(xml, "Action").firstOrNull() ?: return
        val messageId = tags(xml, "MessageID").firstOrNull() ?: return
        val reply: String? = when {
            action.endsWith("/Probe") && typesMatch(tags(xml, "Types").firstOrNull()) ->
                probeMatches(messageId, from.address)
            action.endsWith("/Resolve") && tags(xml, "Address").any { it == endpointUrn } ->
                resolveMatches(messageId, from.address)
            else -> null
        }
        if (reply != null) {
            val data = reply.toByteArray(Charsets.UTF_8)
            DatagramSocket().use { it.send(DatagramPacket(data, data.size, from)) }
            log("wsd: answered ${action.substringAfterLast('/')} from ${from.address.hostAddress}")
        }
    }

    private fun typesMatch(types: String?): Boolean {
        val tokens = types?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()
        if (tokens.isEmpty()) return true // a Probe without Types matches everything
        return tokens.any { it.substringAfter(':') in setOf("Device", "Computer") }
    }

    // ---- HTTP metadata (WS-Transfer Get) ----------------------------------------------

    private fun httpLoop() {
        val server = httpServer ?: return
        while (running) {
            try {
                val s = server.accept()
                daemon("wsd-http-conn") { handleHttp(s) }
            } catch (_: Exception) {
                if (!running) return
            }
        }
    }

    private fun handleHttp(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 5_000
                val input = BufferedInputStream(s.getInputStream())
                val head = readHead(input) ?: return
                val len = Regex("(?im)^content-length:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val body = ByteArray(minOf(len, MAX_BODY))
                var off = 0
                while (off < body.size) {
                    val n = input.read(body, off, body.size - off)
                    if (n < 0) break
                    off += n
                }
                val xml = String(body, 0, off, Charsets.UTF_8)
                val action = tags(xml, "Action").firstOrNull().orEmpty()
                val out = s.getOutputStream()
                if (action.endsWith("/Get")) {
                    val payload = metadata(tags(xml, "MessageID").firstOrNull().orEmpty())
                        .toByteArray(Charsets.UTF_8)
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/soap+xml\r\n" +
                            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray(Charsets.US_ASCII)
                    )
                    out.write(payload)
                    log("wsd: served metadata to ${s.inetAddress.hostAddress}")
                } else {
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                }
                out.flush()
            } catch (e: Exception) {
                log("wsd: http error: ${e.message}")
            }
        }
    }

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < MAX_HEAD) {
            val c = input.read()
            if (c < 0) return null
            sb.append(c.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.toString()
        }
        return null
    }

    // ---- messages ---------------------------------------------------------------------

    /** Our address on the same subnet as [peer] (the one it can actually reach), else the first one. */
    private fun addressFor(peer: InetAddress?): Inet4Address? {
        val all = interfaces()
        val peerBytes = peer?.address
        val match = if (peerBytes != null && peerBytes.size == 4) {
            all.firstOrNull { sameSubnet(it.addr.address, peerBytes, it.prefix) }
        } else null
        return (match ?: all.firstOrNull())?.addr
    }

    private fun xaddrFor(peer: InetAddress?): String {
        val chosen = addressFor(peer)?.hostAddress ?: "127.0.0.1"
        return "http://$chosen:$httpPort/${endpointUrn.removePrefix("urn:uuid:")}"
    }

    // ---- LLMNR (name -> IPv4) ---------------------------------------------------------

    private fun llmnrLoop() {
        val sock = llmnrSocket ?: return
        val buf = ByteArray(1_500)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                sock.receive(p)
                try {
                    handleLlmnr(p.data, p.length, InetSocketAddress(p.address, p.port))
                } catch (e: Exception) {
                    log("llmnr: bad packet: ${e.message}")
                }
            } catch (_: Exception) {
                if (!running) return
            }
        }
    }

    /** Answers an LLMNR query for our own single-label name with our IPv4 address. */
    internal fun handleLlmnr(buf: ByteArray, len: Int, from: InetSocketAddress) {
        if (len < 12) return
        fun u16(at: Int) = ((buf[at].toInt() and 0xFF) shl 8) or (buf[at + 1].toInt() and 0xFF)
        if (u16(2) and 0x8000 != 0) return // already a response
        if (u16(4) != 1) return // exactly one question
        var pos = 12
        val labels = ArrayList<String>()
        while (true) {
            if (pos >= len) return
            val l = buf[pos].toInt() and 0xFF
            pos++
            if (l == 0) break
            if (l and 0xC0 != 0 || pos + l > len) return
            labels.add(String(buf, pos, l, Charsets.US_ASCII))
            pos += l
        }
        if (pos + 4 > len) return
        val qtype = u16(pos)
        val qclass = u16(pos + 2)
        val questionEnd = pos + 4
        if (qclass != 1 || (qtype != 1 && qtype != 28)) return
        if (labels.size != 1 || !labels[0].equals(name, ignoreCase = true)) return

        // A for IPv4; for AAAA we own the name but have no IPv6, so answer with zero records.
        val ip = if (qtype == 1) addressFor(from.address)?.address else null
        val out = java.io.ByteArrayOutputStream()
        out.write(buf, 0, 2) // transaction id
        out.write(0x80); out.write(0x00) // response, no error
        out.write(0); out.write(1) // QDCOUNT
        out.write(0); out.write(if (ip != null) 1 else 0) // ANCOUNT
        out.write(0); out.write(0); out.write(0); out.write(0) // NSCOUNT, ARCOUNT
        out.write(buf, 12, questionEnd - 12)
        if (ip != null) {
            out.write(0xC0); out.write(0x0C) // name = pointer to the question
            out.write(0); out.write(1) // TYPE A
            out.write(0); out.write(1) // CLASS IN
            out.write(0); out.write(0); out.write(0); out.write(30) // TTL 30 s
            out.write(0); out.write(4)
            out.write(ip)
        }
        val data = out.toByteArray()
        DatagramSocket().use { it.send(DatagramPacket(data, data.size, from)) }
        log("llmnr: answered ${labels[0]} -> ${ip?.joinToString(".") { (it.toInt() and 0xFF).toString() } ?: "no AAAA"}")
    }

    private fun envelope(to: String, action: String, relatesTo: String?, body: String): String {
        val relates = if (relatesTo != null) "<wsa:RelatesTo>$relatesTo</wsa:RelatesTo>" else ""
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<soap:Envelope xmlns:soap=\"http://www.w3.org/2003/05/soap-envelope\"" +
            " xmlns:wsa=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\"" +
            " xmlns:wsd=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\"" +
            " xmlns:wsdp=\"http://schemas.xmlsoap.org/ws/2006/02/devprof\"" +
            " xmlns:wsx=\"http://schemas.xmlsoap.org/ws/2004/09/mex\"" +
            " xmlns:pub=\"http://schemas.microsoft.com/windows/pub/2005/07\">" +
            "<soap:Header><wsa:To>$to</wsa:To><wsa:Action>$action</wsa:Action>" +
            "<wsa:MessageID>urn:uuid:${UUID.randomUUID()}</wsa:MessageID>$relates" +
            "<wsd:AppSequence InstanceId=\"$instanceId\" SequenceId=\"$sequenceUrn\"" +
            " MessageNumber=\"${messageNumber.incrementAndGet()}\"/></soap:Header>" +
            "<soap:Body>$body</soap:Body></soap:Envelope>"
    }

    private fun endpointRef() =
        "<wsa:EndpointReference><wsa:Address>$endpointUrn</wsa:Address></wsa:EndpointReference>"

    private fun hello(i: Iface) = envelope(
        DISCOVERY_URN, "$WSD/Hello", null,
        "<wsd:Hello>${endpointRef()}<wsd:Types>wsdp:Device pub:Computer</wsd:Types>" +
            "<wsd:XAddrs>http://${i.addr.hostAddress}:$httpPort/${endpointUrn.removePrefix("urn:uuid:")}</wsd:XAddrs>" +
            "<wsd:MetadataVersion>1</wsd:MetadataVersion></wsd:Hello>"
    )

    private fun bye() = envelope(
        DISCOVERY_URN, "$WSD/Bye", null,
        "<wsd:Bye>${endpointRef()}</wsd:Bye>"
    )

    private fun probeMatches(relatesTo: String, peer: InetAddress?) = envelope(
        ANONYMOUS, "$WSD/ProbeMatches", relatesTo,
        "<wsd:ProbeMatches><wsd:ProbeMatch>${endpointRef()}" +
            "<wsd:Types>wsdp:Device pub:Computer</wsd:Types><wsd:XAddrs>${xaddrFor(peer)}</wsd:XAddrs>" +
            "<wsd:MetadataVersion>1</wsd:MetadataVersion></wsd:ProbeMatch></wsd:ProbeMatches>"
    )

    private fun resolveMatches(relatesTo: String, peer: InetAddress?) = envelope(
        ANONYMOUS, "$WSD/ResolveMatches", relatesTo,
        "<wsd:ResolveMatches><wsd:ResolveMatch>${endpointRef()}" +
            "<wsd:Types>wsdp:Device pub:Computer</wsd:Types><wsd:XAddrs>${xaddrFor(peer)}</wsd:XAddrs>" +
            "<wsd:MetadataVersion>1</wsd:MetadataVersion></wsd:ResolveMatch></wsd:ResolveMatches>"
    )

    private fun metadata(relatesTo: String) = envelope(
        ANONYMOUS, "http://schemas.xmlsoap.org/ws/2004/09/transfer/GetResponse", relatesTo,
        "<wsx:Metadata>" +
            "<wsx:MetadataSection Dialect=\"http://schemas.xmlsoap.org/ws/2006/02/devprof/ThisDevice\">" +
            "<wsdp:ThisDevice><wsdp:FriendlyName>ISOdroid ($name)</wsdp:FriendlyName>" +
            "<wsdp:FirmwareVersion>1.0</wsdp:FirmwareVersion><wsdp:SerialNumber>1</wsdp:SerialNumber>" +
            "</wsdp:ThisDevice></wsx:MetadataSection>" +
            "<wsx:MetadataSection Dialect=\"http://schemas.xmlsoap.org/ws/2006/02/devprof/ThisModel\">" +
            "<wsdp:ThisModel><wsdp:Manufacturer>ISOdroid</wsdp:Manufacturer>" +
            "<wsdp:ModelName>ISOdroid</wsdp:ModelName><pub:DeviceCategory>Computers</pub:DeviceCategory>" +
            "</wsdp:ThisModel></wsx:MetadataSection>" +
            "<wsx:MetadataSection Dialect=\"http://schemas.xmlsoap.org/ws/2006/02/devprof/Relationship\">" +
            "<wsdp:Relationship Type=\"http://schemas.xmlsoap.org/ws/2006/02/devprof/host\"><wsdp:Host>" +
            "${endpointRef()}<wsdp:Types>pub:Computer</wsdp:Types><wsdp:ServiceId>$endpointUrn</wsdp:ServiceId>" +
            "<pub:Computer>$name/Workgroup:$workgroup</pub:Computer></wsdp:Host></wsdp:Relationship>" +
            "</wsx:MetadataSection></wsx:Metadata>"
    )

    companion object {
        const val WSD_PORT = 3702
        const val HTTP_PORT = 5357
        const val LLMNR_PORT = 5355
        private const val LLMNR_GROUP = "224.0.0.252"
        private const val GROUP = "239.255.255.250"
        private const val WSD = "http://schemas.xmlsoap.org/ws/2005/04/discovery"
        private const val DISCOVERY_URN = "urn:schemas-xmlsoap-org:ws:2005:04:discovery"
        private const val ANONYMOUS = "http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous"
        private const val ANNOUNCE_INTERVAL_MS = 60_000L
        private const val MAX_HEAD = 16 * 1024
        private const val MAX_BODY = 64 * 1024

        /** Cellular, VPN and tunnel interfaces are not where a LAN client lives. */
        private val SKIP_PREFIXES = listOf("rmnet", "v4-rmnet", "ccmni", "wwan", "pdp", "clat", "ppp", "tun", "dummy")

        /** Windows computer names: letters, digits and '-', at most 15 characters. */
        fun sanitizeHostName(value: String): String {
            val s = value.filter { it.code < 128 && (it.isLetterOrDigit() || it == '-') }.take(15).trim('-')
            return s.ifEmpty { "ISOdroid" }
        }

        /** Texts of every element called [local], whatever its namespace prefix. */
        internal fun tags(xml: String, local: String): List<String> =
            Regex("<(?:[\\w.-]+:)?$local(?:\\s[^>]*)?>([^<]*)</(?:[\\w.-]+:)?$local>")
                .findAll(xml).map { it.groupValues[1].trim() }.toList()

        internal fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
            if (a.size != b.size || prefix < 0) return false
            var bits = prefix
            for (i in a.indices) {
                if (bits <= 0) return true
                val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
                if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
                bits -= 8
            }
            return true
        }
    }
}
