package com.usbtether.proxy.proxy

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin SOCKS5 (RFC 1928) TCP proxy server.
 *
 * Security invariant: always binds strictly to a loopback address (default 127.0.0.1:1080)
 * so the server is never exposed to Wi-Fi or cellular networks.
 */
class Socks5Server(
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    private val onStatsChanged: (() -> Unit)? = null,
) {
    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 1080
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        private const val DEFAULT_MAX_CONNECTIONS = 512
        private const val BUFFER_SIZE = 128 * 1024
        private const val SOCKET_BUFFER_SIZE = 256 * 1024
        private const val UOT_READ_BUFFER_SIZE = 64 * 1024
        private const val DNS_CACHE_TTL_MS = 60_000L
        private const val DNS_CACHE_MAX_SIZE = 1024

        private const val SOCKS_VERSION = 0x05
        private const val AUTH_NO_AUTH = 0x00
        private const val AUTH_NO_ACCEPTABLE = 0xFF

        private const val CMD_CONNECT = 0x01

        private const val ATYP_IPV4 = 0x01
        private const val ATYP_DOMAIN = 0x03
        private const val ATYP_IPV6 = 0x04

        private const val REP_SUCCEEDED = 0x00
        private const val REP_GENERAL_FAILURE = 0x01
        private const val REP_NETWORK_UNREACHABLE = 0x03
        private const val REP_HOST_UNREACHABLE = 0x04
        private const val REP_CONNECTION_REFUSED = 0x05
        private const val REP_COMMAND_NOT_SUPPORTED = 0x07
        private const val REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08

        // sing-box UDP-over-TCP (UoT) v2 protocol constants (SagerNet/sing common/uot)
        const val UOT_V2_MAGIC_ADDRESS = "sp.v2.udp-over-tcp.arpa"
        private const val UOT_ATYP_IPV4 = 0x00
        private const val UOT_ATYP_IPV6 = 0x01
        private const val UOT_ATYP_DOMAIN = 0x02
        private const val MAX_UDP_PACKET_SIZE = 65_535
        private const val UDP_IDLE_TIMEOUT_MS = 120_000

        private val ZERO_IPV4 = byteArrayOf(0, 0, 0, 0)
    }

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicInteger(0)
    private val totalConnections = AtomicLong(0L)
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeUdpSockets = ConcurrentHashMap.newKeySet<DatagramSocket>()
    private val dnsCache = ConcurrentHashMap<String, CachedAddress>()
    private val threadSeq = AtomicInteger(1)

    private data class CachedAddress(val address: InetAddress, val expiresAtMs: Long)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    var startedAtMillis: Long? = null
        private set

    val isRunning: Boolean
        get() = running.get()

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    fun getActiveConnections(): Int = activeConnections.get()
    fun getTotalConnections(): Long = totalConnections.get()
    fun getBytesSent(): Long = bytesSent.get()
    fun getBytesReceived(): Long = bytesReceived.get()

    fun resetCounters() {
        bytesSent.set(0L)
        bytesReceived.set(0L)
        totalConnections.set(0L)
        onStatsChanged?.invoke()
    }

    /**
     * Binds strictly to the loopback address and starts accepting connections.
     * Throws [IllegalArgumentException] if [host] is not a loopback address.
     * Throws [IOException] if binding fails (e.g. port already in use).
     */
    fun start() {
        if (running.get()) return

        val bindAddress = InetAddress.getByName(host)
        require(bindAddress.isLoopbackAddress) {
            "Güvenlik kuralı: SOCKS5 sunucusu yalnızca loopback (127.0.0.1) adresini dinleyebilir. Verilen adres: $host"
        }

        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(bindAddress, port), 128)
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }

        val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "socks5-worker-${threadSeq.getAndIncrement()}").apply {
                isDaemon = true
            }
        }

        serverSocket = socket
        executor = pool
        startedAtMillis = System.currentTimeMillis()
        running.set(true)
        onStatsChanged?.invoke()

        val loop = Thread({ acceptLoop(socket, pool) }, "socks5-accept").apply {
            isDaemon = true
        }
        acceptThread = loop
        loop.start()
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        startedAtMillis = null

        val ss = serverSocket
        serverSocket = null
        if (ss != null) {
            runCatching { ss.close() }
        }

        // Force-close all active sockets so blocked read()/receive() calls unwind immediately.
        val iterator = activeSockets.iterator()
        while (iterator.hasNext()) {
            val s = iterator.next()
            iterator.remove()
            runCatching { s.close() }
        }
        val udpIterator = activeUdpSockets.iterator()
        while (udpIterator.hasNext()) {
            val ds = udpIterator.next()
            udpIterator.remove()
            runCatching { ds.close() }
        }

        val pool = executor
        executor = null
        pool?.shutdownNow()
        dnsCache.clear()

        acceptThread?.interrupt()
        acceptThread = null

        if (wasRunning) {
            onStatsChanged?.invoke()
        }
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        try {
            while (running.get() && !server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (!running.get() || server.isClosed) break
                    continue
                }

                if (activeConnections.get() >= maxConnections) {
                    runCatching { client.close() }
                    continue
                }

                try {
                    configureTcpSocket(client)
                    pool.execute { handleClient(client, pool) }
                } catch (_: Exception) {
                    runCatching { client.close() }
                }
            }
        } finally {
            if (running.getAndSet(false)) {
                startedAtMillis = null
                onStatsChanged?.invoke()
            }
        }
    }

    private fun handleClient(client: Socket, pool: ExecutorService) {
        activeSockets.add(client)
        activeConnections.incrementAndGet()
        totalConnections.incrementAndGet()
        onStatsChanged?.invoke()

        var target: Socket? = null
        try {
            // Short timeout while negotiating the SOCKS5 handshake to avoid stuck half-open clients.
            client.soTimeout = connectTimeoutMs
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            if (!negotiateAuth(clientIn, clientOut)) {
                return
            }

            val request = readRequest(clientIn, clientOut) ?: return
            if (request.command != CMD_CONNECT) {
                sendReply(clientOut, REP_COMMAND_NOT_SUPPORTED, ZERO_IPV4, 0)
                return
            }

            // sing-box UDP-over-TCP v2 magic destination
            if (request.host.equals(UOT_V2_MAGIC_ADDRESS, ignoreCase = true)) {
                client.soTimeout = 0
                sendReply(clientOut, REP_SUCCEEDED, ZERO_IPV4, 0)
                handleUdpOverTcpV2(clientIn, clientOut, pool)
                return
            }

            val remote = connectTarget(request.host, request.port, clientOut) ?: return
            target = remote
            activeSockets.add(remote)

            // Disable read timeout once the tunnel is established so idle keep-alive sockets stay open.
            client.soTimeout = 0
            remote.soTimeout = 0

            val localAddr = remote.localAddress
            val replyAddrBytes = when (localAddr) {
                is Inet4Address -> localAddr.address
                is Inet6Address -> localAddr.address
                else -> ZERO_IPV4
            }
            sendReply(clientOut, REP_SUCCEEDED, replyAddrBytes, remote.localPort)

            relayBidirectional(client, remote, pool)
        } catch (_: IOException) {
            // Connection dropped or timed out; clean up quietly.
        } finally {
            if (target != null) {
                activeSockets.remove(target)
                runCatching { target.close() }
            }
            activeSockets.remove(client)
            runCatching { client.close() }
            activeConnections.decrementAndGet()
            onStatsChanged?.invoke()
        }
    }

    private fun negotiateAuth(input: InputStream, output: OutputStream): Boolean {
        val version = input.read()
        if (version != SOCKS_VERSION) return false

        val methodCount = input.read()
        if (methodCount <= 0) return false

        val methods = readExact(input, methodCount)
        val supportsNoAuth = methods.any { (it.toInt() and 0xFF) == AUTH_NO_AUTH }
        return if (supportsNoAuth) {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NO_AUTH.toByte()))
            output.flush()
            true
        } else {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NO_ACCEPTABLE.toByte()))
            output.flush()
            false
        }
    }

    private data class SocksRequest(
        val command: Int,
        val host: String,
        val port: Int,
    )

    private fun readRequest(input: InputStream, output: OutputStream): SocksRequest? {
        val header = readExact(input, 4)
        val version = header[0].toInt() and 0xFF
        val command = header[1].toInt() and 0xFF
        val addressType = header[3].toInt() and 0xFF

        if (version != SOCKS_VERSION) return null

        val host = when (addressType) {
            ATYP_IPV4 -> {
                val raw = readExact(input, 4)
                InetAddress.getByAddress(raw).hostAddress ?: return null
            }

            ATYP_DOMAIN -> {
                val len = input.read()
                if (len <= 0) {
                    sendReply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED, ZERO_IPV4, 0)
                    return null
                }
                val domainBytes = readExact(input, len)
                String(domainBytes, StandardCharsets.UTF_8)
            }

            ATYP_IPV6 -> {
                val raw = readExact(input, 16)
                InetAddress.getByAddress(raw).hostAddress ?: return null
            }

            else -> {
                sendReply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED, ZERO_IPV4, 0)
                return null
            }
        }

        val portBytes = readExact(input, 2)
        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
        val isUotMagic = addressType == ATYP_DOMAIN &&
            host.equals(UOT_V2_MAGIC_ADDRESS, ignoreCase = true)
        if (!isUotMagic && port !in 1..65535) {
            sendReply(output, REP_GENERAL_FAILURE, ZERO_IPV4, 0)
            return null
        }

        return SocksRequest(command = command, host = host, port = port)
    }

    private fun configureTcpSocket(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
        runCatching { socket.sendBufferSize = SOCKET_BUFFER_SIZE }
        runCatching { socket.receiveBufferSize = SOCKET_BUFFER_SIZE }
    }

    private fun resolveHostCached(host: String): InetAddress {
        parseLiteralIpv4(host)?.let { return InetAddress.getByAddress(it) }

        val now = System.currentTimeMillis()
        val cached = dnsCache[host]
        if (cached != null && cached.expiresAtMs > now) {
            return cached.address
        }

        val resolved = InetAddress.getByName(host)
        if (dnsCache.size >= DNS_CACHE_MAX_SIZE) {
            dnsCache.entries.removeIf { it.value.expiresAtMs <= now }
            if (dnsCache.size >= DNS_CACHE_MAX_SIZE) {
                dnsCache.clear()
            }
        }
        dnsCache[host] = CachedAddress(resolved, now + DNS_CACHE_TTL_MS)
        return resolved
    }

    private fun parseLiteralIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            bytes[i] = num.toByte()
        }
        return bytes
    }

    private fun connectTarget(host: String, port: Int, clientOut: OutputStream): Socket? {
        val socket = Socket()
        return try {
            configureTcpSocket(socket)
            val resolved = resolveHostCached(host)
            socket.connect(InetSocketAddress(resolved, port), connectTimeoutMs)
            socket
        } catch (e: UnknownHostException) {
            runCatching { socket.close() }
            sendReply(clientOut, REP_HOST_UNREACHABLE, ZERO_IPV4, 0)
            null
        } catch (e: ConnectException) {
            runCatching { socket.close() }
            sendReply(clientOut, REP_CONNECTION_REFUSED, ZERO_IPV4, 0)
            null
        } catch (e: NoRouteToHostException) {
            runCatching { socket.close() }
            sendReply(clientOut, REP_NETWORK_UNREACHABLE, ZERO_IPV4, 0)
            null
        } catch (e: SocketTimeoutException) {
            runCatching { socket.close() }
            sendReply(clientOut, REP_HOST_UNREACHABLE, ZERO_IPV4, 0)
            null
        } catch (e: IOException) {
            runCatching { socket.close() }
            sendReply(clientOut, REP_GENERAL_FAILURE, ZERO_IPV4, 0)
            null
        }
    }

    private fun relayBidirectional(client: Socket, target: Socket, pool: ExecutorService) {
        val downloadFuture = pool.submit {
            copyStream(
                source = target.getInputStream(),
                destination = client.getOutputStream(),
                counter = bytesReceived,
                onHalfClose = { runCatching { client.shutdownOutput() } },
            )
        }

        try {
            copyStream(
                source = client.getInputStream(),
                destination = target.getOutputStream(),
                counter = bytesSent,
                onHalfClose = { runCatching { target.shutdownOutput() } },
            )
        } finally {
            runCatching { downloadFuture.get() }
        }
    }

    private fun copyStream(
        source: InputStream,
        destination: OutputStream,
        counter: AtomicLong,
        onHalfClose: () -> Unit,
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (running.get()) {
                val read = source.read(buffer)
                if (read == -1) {
                    onHalfClose()
                    break
                }
                if (read > 0) {
                    destination.write(buffer, 0, read)
                    destination.flush()
                    counter.addAndGet(read.toLong())
                }
            }
        } catch (_: IOException) {
            // One side closed or reset the socket.
        }
    }

    private fun sendReply(output: OutputStream, replyCode: Int, addressBytes: ByteArray, port: Int) {
        val atyp = if (addressBytes.size == 16) ATYP_IPV6 else ATYP_IPV4
        val addr = if (addressBytes.size == 4 || addressBytes.size == 16) addressBytes else ZERO_IPV4
        val packet = ByteArray(4 + addr.size + 2)
        packet[0] = SOCKS_VERSION.toByte()
        packet[1] = replyCode.toByte()
        packet[2] = 0x00
        packet[3] = atyp.toByte()
        System.arraycopy(addr, 0, packet, 4, addr.size)
        packet[4 + addr.size] = ((port shr 8) and 0xFF).toByte()
        packet[5 + addr.size] = (port and 0xFF).toByte()
        runCatching {
            output.write(packet)
            output.flush()
        }
    }

    /**
     * Handles sing-box UDP-over-TCP (UoT) v2 streams (`sp.v2.udp-over-tcp.arpa`).
     *
     * Initial request header uses standard SOCKS5 ATYP (0x01=IPv4, 0x03=domain, 0x04=IPv6).
     * Per-packet headers (when isConnect == false) use sing's uot.AddrParser ATYP
     * (0x00=IPv4, 0x01=IPv6, 0x02=domain) followed by u16be port and u16be length.
     */
    private fun handleUdpOverTcpV2(
        clientIn: InputStream,
        clientOut: OutputStream,
        pool: ExecutorService,
    ) {
        val bufferedIn = BufferedInputStream(clientIn, UOT_READ_BUFFER_SIZE)
        val isConnectByte = bufferedIn.read()
        if (isConnectByte == -1) return
        val isConnect = isConnectByte != 0

        val initialDest = readSocksAddrPort(bufferedIn) ?: return
        val udpSocket = DatagramSocket().apply {
            soTimeout = UDP_IDLE_TIMEOUT_MS
            runCatching { sendBufferSize = SOCKET_BUFFER_SIZE }
            runCatching { receiveBufferSize = SOCKET_BUFFER_SIZE }
        }
        activeUdpSockets.add(udpSocket)

        var connectedAddress: InetAddress? = null
        var connectedPort = 0
        if (isConnect && initialDest.host.isNotEmpty() && initialDest.port in 1..65535) {
            connectedAddress = runCatching { resolveHostCached(initialDest.host) }.getOrNull()
            connectedPort = initialDest.port
            if (connectedAddress == null) {
                activeUdpSockets.remove(udpSocket)
                runCatching { udpSocket.close() }
                return
            }
        }

        val tcpClosed = AtomicBoolean(false)
        val receiveFuture = pool.submit {
            val recvBuffer = ByteArray(MAX_UDP_PACKET_SIZE)
            // Reuse a single framing buffer to avoid per-packet heap allocations.
            val frameBuffer = ByteArray(1 + 16 + 2 + 2 + MAX_UDP_PACKET_SIZE)
            try {
                while (running.get() && !tcpClosed.get() && !udpSocket.isClosed) {
                    val packet = DatagramPacket(recvBuffer, recvBuffer.size)
                    try {
                        udpSocket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: SocketException) {
                        break
                    } catch (_: IOException) {
                        break
                    }

                    val dataLen = packet.length
                    if (dataLen < 0 || dataLen > MAX_UDP_PACKET_SIZE) continue

                    val frameLen = writeUotV2PacketFrame(
                        dest = frameBuffer,
                        isConnect = isConnect,
                        sourceAddress = packet.address,
                        sourcePort = packet.port,
                        data = packet.data,
                        offset = packet.offset,
                        length = dataLen,
                    )
                    synchronized(clientOut) {
                        clientOut.write(frameBuffer, 0, frameLen)
                        clientOut.flush()
                    }
                    bytesReceived.addAndGet(dataLen.toLong())
                }
            } catch (_: IOException) {
                // Client TCP side closed.
            }
        }

        try {
            val lenBuf = ByteArray(2)
            var payloadBuf = ByteArray(2048)
            while (running.get() && !udpSocket.isClosed) {
                val destAddr: InetAddress?
                val destPort: Int

                if (isConnect) {
                    destAddr = connectedAddress ?: break
                    destPort = connectedPort
                } else {
                    val pktDest = readUotAddrPort(bufferedIn) ?: break
                    if (pktDest.port !in 1..65535) break
                    destAddr = runCatching { resolveHostCached(pktDest.host) }.getOrNull()
                    destPort = pktDest.port
                }

                if (!readExactInto(bufferedIn, lenBuf, 2)) break
                val payloadLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
                if (payloadLen > payloadBuf.size) {
                    payloadBuf = ByteArray(payloadLen)
                }
                if (!readExactInto(bufferedIn, payloadBuf, payloadLen)) break

                if (destAddr != null) {
                    val outPacket = DatagramPacket(payloadBuf, 0, payloadLen, destAddr, destPort)
                    runCatching {
                        udpSocket.send(outPacket)
                        bytesSent.addAndGet(payloadLen.toLong())
                    }
                }
            }
        } finally {
            tcpClosed.set(true)
            activeUdpSockets.remove(udpSocket)
            runCatching { udpSocket.close() }
            runCatching { receiveFuture.get() }
        }
    }

    private data class UdpDest(val host: String, val port: Int)

    private fun readSocksAddrPort(input: InputStream): UdpDest? {
        val atyp = input.read()
        if (atyp == -1) return null
        val host = when (atyp) {
            0x00 -> return UdpDest("", 0) // AddressFamilyEmpty
            ATYP_IPV4 -> {
                val raw = readExactOrNull(input, 4) ?: return null
                InetAddress.getByAddress(raw).hostAddress ?: return null
            }

            ATYP_DOMAIN -> {
                val len = input.read()
                if (len < 0) return null
                val bytes = readExactOrNull(input, len) ?: return null
                String(bytes, StandardCharsets.UTF_8)
            }

            ATYP_IPV6 -> {
                val raw = readExactOrNull(input, 16) ?: return null
                InetAddress.getByAddress(raw).hostAddress ?: return null
            }

            else -> return null
        }
        val portBytes = readExactOrNull(input, 2) ?: return null
        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
        return UdpDest(host, port)
    }

    private fun readUotAddrPort(input: InputStream): UdpDest? {
        val atyp = input.read()
        if (atyp == -1) return null
        val host = when (atyp) {
            UOT_ATYP_IPV4 -> {
                val raw = readExactOrNull(input, 4) ?: return null
                InetAddress.getByAddress(raw).hostAddress ?: return null
            }

            UOT_ATYP_IPV6 -> {
                val raw = readExactOrNull(input, 16) ?: return null
                InetAddress.getByAddress(raw).hostAddress ?: return null
            }

            UOT_ATYP_DOMAIN -> {
                val len = input.read()
                if (len <= 0) return null
                val bytes = readExactOrNull(input, len) ?: return null
                String(bytes, StandardCharsets.UTF_8)
            }

            else -> return null
        }
        val portBytes = readExactOrNull(input, 2) ?: return null
        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
        return UdpDest(host, port)
    }

    private fun writeUotV2PacketFrame(
        dest: ByteArray,
        isConnect: Boolean,
        sourceAddress: InetAddress,
        sourcePort: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (isConnect) {
            dest[0] = ((length shr 8) and 0xFF).toByte()
            dest[1] = (length and 0xFF).toByte()
            System.arraycopy(data, offset, dest, 2, length)
            return 2 + length
        }

        val addrBytes = sourceAddress.address
        val uotAtyp = if (addrBytes.size == 16) UOT_ATYP_IPV6 else UOT_ATYP_IPV4
        var pos = 0
        dest[pos++] = uotAtyp.toByte()
        System.arraycopy(addrBytes, 0, dest, pos, addrBytes.size)
        pos += addrBytes.size
        dest[pos++] = ((sourcePort shr 8) and 0xFF).toByte()
        dest[pos++] = (sourcePort and 0xFF).toByte()
        dest[pos++] = ((length shr 8) and 0xFF).toByte()
        dest[pos++] = (length and 0xFF).toByte()
        System.arraycopy(data, offset, dest, pos, length)
        return pos + length
    }

    private fun readExactInto(input: InputStream, buffer: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) return false
            offset += read
        }
        return true
    }

    private fun readExactOrNull(input: InputStream, length: Int): ByteArray? {
        return try {
            readExact(input, length)
        } catch (_: EOFException) {
            null
        }
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) {
                throw EOFException("Unexpected EOF while reading SOCKS5 frame")
            }
            offset += read
        }
        return buffer
    }
}
