package com.usbtether.proxy.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

class Socks5ServerTest {

    @Test(expected = IllegalArgumentException::class)
    fun refusesNonLoopbackBindAddress() {
        val server = Socks5Server(host = "0.0.0.0", port = 0)
        server.start()
    }

    @Test
    fun relaysIpv4TrafficAndTracksBytes() {
        val echoServer = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            echoServer.use { ss ->
                ss.accept().use { s ->
                    val buf = ByteArray(1024)
                    val n = s.getInputStream().read(buf)
                    if (n > 0) {
                        s.getOutputStream().write(buf, 0, n)
                        s.getOutputStream().flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val proxy = Socks5Server(host = "127.0.0.1", port = 0)
        proxy.start()
        try {
            assertTrue(proxy.isRunning)
            val payload = "merhaba-usb-tether".toByteArray(StandardCharsets.UTF_8)

            Socket("127.0.0.1", proxy.actualPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                // Greeting: VER=5, NMETHODS=1, NO_AUTH=0
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertArrayEquals(byteArrayOf(0x05, 0x00), readExact(inp, 2))

                // Request: CONNECT 127.0.0.1:<echoPort>
                val port = echoServer.localPort
                out.write(
                    byteArrayOf(
                        0x05, 0x01, 0x00, 0x01,
                        127, 0, 0, 1,
                        ((port shr 8) and 0xFF).toByte(),
                        (port and 0xFF).toByte(),
                    )
                )
                out.flush()

                val replyHeader = readExact(inp, 4)
                assertEquals(0x05, replyHeader[0].toInt() and 0xFF)
                assertEquals(0x00, replyHeader[1].toInt() and 0xFF)
                readReplyTail(inp, replyHeader[3].toInt() and 0xFF)

                // Echo round-trip
                out.write(payload)
                out.flush()
                client.shutdownOutput()

                val response = readAll(inp)
                assertArrayEquals(payload, response)
            }

            echoThread.join(2000)
            Thread.sleep(100)
            assertEquals(1L, proxy.getTotalConnections())
            assertEquals(payload.size.toLong(), proxy.getBytesSent())
            assertEquals(payload.size.toLong(), proxy.getBytesReceived())
        } finally {
            proxy.stop()
            assertFalse(proxy.isRunning)
        }
    }

    @Test
    fun relaysDomainNameAndRejectsUnsupportedCommand() {
        val echoServer = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            echoServer.use { ss ->
                ss.accept().use { s ->
                    val buf = ByteArray(1024)
                    val n = s.getInputStream().read(buf)
                    if (n > 0) {
                        s.getOutputStream().write(buf, 0, n)
                        s.getOutputStream().flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val proxy = Socks5Server(host = "127.0.0.1", port = 0)
        proxy.start()
        try {
            // 1) Domain CONNECT to "localhost"
            Socket("127.0.0.1", proxy.actualPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertArrayEquals(byteArrayOf(0x05, 0x00), readExact(inp, 2))

                val domain = "localhost".toByteArray(StandardCharsets.UTF_8)
                val port = echoServer.localPort
                val req = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0x05, 0x01, 0x00, 0x03, domain.size.toByte()))
                    write(domain)
                    write((port shr 8) and 0xFF)
                    write(port and 0xFF)
                }.toByteArray()
                out.write(req)
                out.flush()

                val replyHeader = readExact(inp, 4)
                assertEquals(0x00, replyHeader[1].toInt() and 0xFF)
                readReplyTail(inp, replyHeader[3].toInt() and 0xFF)

                val data = "ping".toByteArray(StandardCharsets.UTF_8)
                out.write(data)
                out.flush()
                client.shutdownOutput()
                assertArrayEquals(data, readAll(inp))
            }
            echoThread.join(2000)

            // 2) Unsupported command (BIND = 0x02) must return REP_COMMAND_NOT_SUPPORTED (0x07)
            Socket("127.0.0.1", proxy.actualPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertArrayEquals(byteArrayOf(0x05, 0x00), readExact(inp, 2))

                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x01, 127, 0, 0, 1, 0x00, 0x50))
                out.flush()

                val replyHeader = readExact(inp, 4)
                assertEquals(0x07, replyHeader[1].toInt() and 0xFF)
            }
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun relaysUdpOverTcpV2PacketAndConnectModes() {
        val udpEcho = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            udpEcho.use { ds ->
                val buf = ByteArray(2048)
                repeat(2) {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    ds.send(DatagramPacket(pkt.data, pkt.length, pkt.address, pkt.port))
                }
            }
        }.apply { isDaemon = true; start() }

        val proxy = Socks5Server(host = "127.0.0.1", port = 0)
        proxy.start()
        try {
            val udpPort = udpEcho.localPort

            // 1) Packet mode (isConnect = 0) using uot.AddrParser (IPv4 = 0x00)
            Socket("127.0.0.1", proxy.actualPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertArrayEquals(byteArrayOf(0x05, 0x00), readExact(inp, 2))

                val magic = Socks5Server.UOT_V2_MAGIC_ADDRESS.toByteArray(StandardCharsets.UTF_8)
                val connectReq = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0x05, 0x01, 0x00, 0x03, magic.size.toByte()))
                    write(magic)
                    write(byteArrayOf(0x00, 0x00)) // port 0
                }.toByteArray()
                out.write(connectReq)
                out.flush()

                val replyHeader = readExact(inp, 4)
                assertEquals(0x00, replyHeader[1].toInt() and 0xFF)
                readReplyTail(inp, replyHeader[3].toInt() and 0xFF)

                // UoT v2 header: isConnect=0, SocksaddrSerializer IPv4 0.0.0.0:0
                out.write(byteArrayOf(0x00, 0x01, 0, 0, 0, 0, 0, 0))
                // Frame: uot.AddrParser IPv4 (0x00) 127.0.0.1:<udpPort>, len, payload
                val msg = "merhaba-udp-packet".toByteArray(StandardCharsets.UTF_8)
                out.write(
                    byteArrayOf(
                        0x00, 127, 0, 0, 1,
                        ((udpPort shr 8) and 0xFF).toByte(), (udpPort and 0xFF).toByte(),
                        ((msg.size shr 8) and 0xFF).toByte(), (msg.size and 0xFF).toByte(),
                    )
                )
                out.write(msg)
                out.flush()

                // Read response frame
                val respHeader = readExact(inp, 1 + 4 + 2 + 2)
                assertEquals(0x00, respHeader[0].toInt() and 0xFF) // uot IPv4
                assertEquals(127, respHeader[1].toInt() and 0xFF)
                val respPort = ((respHeader[5].toInt() and 0xFF) shl 8) or (respHeader[6].toInt() and 0xFF)
                val respLen = ((respHeader[7].toInt() and 0xFF) shl 8) or (respHeader[8].toInt() and 0xFF)
                assertEquals(udpPort, respPort)
                assertEquals(msg.size, respLen)
                assertArrayEquals(msg, readExact(inp, respLen))
            }

            // 2) Connect mode (isConnect = 1) using SocksaddrSerializer IPv4 127.0.0.1:<udpPort>
            Socket("127.0.0.1", proxy.actualPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertArrayEquals(byteArrayOf(0x05, 0x00), readExact(inp, 2))

                val magic = Socks5Server.UOT_V2_MAGIC_ADDRESS.toByteArray(StandardCharsets.UTF_8)
                val connectReq = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0x05, 0x01, 0x00, 0x03, magic.size.toByte()))
                    write(magic)
                    write(byteArrayOf(0x00, 0x00))
                }.toByteArray()
                out.write(connectReq)
                out.flush()

                val replyHeader = readExact(inp, 4)
                assertEquals(0x00, replyHeader[1].toInt() and 0xFF)
                readReplyTail(inp, replyHeader[3].toInt() and 0xFF)

                // UoT v2 header: isConnect=1, SocksaddrSerializer IPv4 127.0.0.1:<udpPort>
                out.write(
                    byteArrayOf(
                        0x01, 0x01, 127, 0, 0, 1,
                        ((udpPort shr 8) and 0xFF).toByte(), (udpPort and 0xFF).toByte(),
                    )
                )
                val msg = "merhaba-udp-connect".toByteArray(StandardCharsets.UTF_8)
                out.write(byteArrayOf(((msg.size shr 8) and 0xFF).toByte(), (msg.size and 0xFF).toByte()))
                out.write(msg)
                out.flush()

                val lenBytes = readExact(inp, 2)
                val respLen = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
                assertEquals(msg.size, respLen)
                assertArrayEquals(msg, readExact(inp, respLen))
            }

            echoThread.join(2000)
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun formatBytesFormatsHumanReadableUnits() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.00 KB", formatBytes(1024))
        assertEquals("1.50 MB", formatBytes(1024L * 1024L + 512L * 1024L))
    }

    private fun readReplyTail(inp: InputStream, atyp: Int) {
        when (atyp) {
            0x01 -> readExact(inp, 4 + 2)
            0x04 -> readExact(inp, 16 + 2)
            else -> throw AssertionError("Unexpected ATYP: $atyp")
        }
    }

    private fun readExact(inp: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(buf, off, len - off)
            if (n < 0) throw AssertionError("Unexpected EOF")
            off += n
        }
        return buf
    }

    private fun readAll(inp: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (true) {
            val n = inp.read(buf)
            if (n == -1) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
