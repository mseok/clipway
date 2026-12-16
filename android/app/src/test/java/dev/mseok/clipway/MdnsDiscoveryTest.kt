package dev.mseok.clipway

import dev.mseok.clipway.protocol.Wire
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class MdnsDiscoveryTest {
    @Test
    fun buildsValidLegacyUnicastPtrQuery() {
        val query = MdnsProbe.buildPtrQuery(0x1234, Wire.SERVICE_TYPE)
        // Header: txId=0x1234, flags=0x0000, qd=1, an=0, ns=0, ar=0
        assertEquals(0x12, query[0].toInt() and 0xFF)
        assertEquals(0x34, query[1].toInt() and 0xFF)
        assertEquals(0x00, query[2].toInt() and 0xFF)
        assertEquals(0x00, query[3].toInt() and 0xFF)
        assertEquals(1, query[5].toInt() and 0xFF)
        // QNAME: _clipway._tcp.local. + QTYPE=PTR(12) + QCLASS=IN(1)
        val expectedSuffix = byteArrayOf(
            8, '_'.code.toByte(), 'c'.code.toByte(), 'l'.code.toByte(), 'i'.code.toByte(),
            'p'.code.toByte(), 'w'.code.toByte(), 'a'.code.toByte(), 'y'.code.toByte(),
            4, '_'.code.toByte(), 't'.code.toByte(), 'c'.code.toByte(), 'p'.code.toByte(),
            5, 'l'.code.toByte(), 'o'.code.toByte(), 'c'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(),
            0,
            0, 12, 0, 1,
        )
        assertEquals(12 + expectedSuffix.size, query.size)
        assertTrue(query.copyOfRange(12, query.size).contentEquals(expectedSuffix))
    }

    @Test
    fun parsesMacOsStyleCompressedPtrSrvAResponse() {
        val response = buildMacStyleResponse(
            txId = 0x4242,
            service = "_clipway._tcp.local",
            instance = "MacBook Air._clipway._tcp.local",
            host = "macbook-air.local",
            ipv4 = byteArrayOf(10, 160.toByte(), 97, 219.toByte()),
            includeSrvAndA = true,
        )
        val addrs = MdnsProbe.parsePtrResponse(response, response.size, 0x4242, Wire.SERVICE_TYPE)
        assertEquals(listOf("10.160.97.219"), addrs.map { it.hostAddress })
    }

    @Test
    fun fallsBackToSourceAddressWhenOnlyPtrRecordIsReturned() {
        val response = buildMacStyleResponse(
            txId = 0x7777,
            service = "_clipway._tcp.local",
            instance = "Mac._clipway._tcp.local",
            host = "mac.local",
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 43, 88),
            includeSrvAndA = false,
        )
        val source = InetAddress.getByName("192.168.43.88") as Inet4Address
        val addrs = MdnsProbe.parsePtrResponse(response, response.size, 0x7777, Wire.SERVICE_TYPE, source)
        assertEquals(listOf("192.168.43.88"), addrs.map { it.hostAddress })
    }

    @Test
    fun rejectsWrongTxIdGoodbyeWrongServiceAndMalformedPackets() {
        val valid = buildMacStyleResponse(
            txId = 0x1111,
            service = "_clipway._tcp.local",
            instance = "Mac._clipway._tcp.local",
            host = "mac.local",
            ipv4 = byteArrayOf(10, 0, 0, 2),
            includeSrvAndA = true,
        )
        assertTrue(MdnsProbe.parsePtrResponse(valid, valid.size, 0x2222, Wire.SERVICE_TYPE).isEmpty())

        val goodbye = buildMacStyleResponse(
            txId = 0x1111,
            service = "_clipway._tcp.local",
            instance = "Mac._clipway._tcp.local",
            host = "mac.local",
            ipv4 = byteArrayOf(10, 0, 0, 2),
            includeSrvAndA = true,
            ttl = 0,
        )
        assertTrue(MdnsProbe.parsePtrResponse(goodbye, goodbye.size, 0x1111, Wire.SERVICE_TYPE).isEmpty())

        val otherService = buildMacStyleResponse(
            txId = 0x1111,
            service = "_airplay._tcp.local",
            instance = "TV._airplay._tcp.local",
            host = "tv.local",
            ipv4 = byteArrayOf(10, 0, 0, 3),
            includeSrvAndA = true,
        )
        assertTrue(MdnsProbe.parsePtrResponse(otherService, otherService.size, 0x1111, Wire.SERVICE_TYPE).isEmpty())

        // Compression pointer loop must fail safely without throwing or hanging.
        val loop = byteArrayOf(
            0x11, 0x11, 0x84.toByte(), 0x00, 0, 0, 0, 1, 0, 0, 0, 0,
            0xC0.toByte(), 0x0C, 0, 12, 0, 1, 0, 0, 0, 10, 0, 2, 0xC0.toByte(), 0x0C,
        )
        assertTrue(MdnsProbe.parsePtrResponse(loop, loop.size, 0x1111, Wire.SERVICE_TYPE).isEmpty())

        // Truncated packet.
        assertTrue(MdnsProbe.parsePtrResponse(valid.copyOf(10), 10, 0x1111, Wire.SERVICE_TYPE).isEmpty())
    }

    @Test
    fun selectsTetheringAndWifiInterfacesAndExcludesCellularAndVpn() {
        for (name in listOf("wlan0", "swlan0", "ap0", "wlan1", "rndis0", "ncm0", "usb0", "bt-pan", "eth0")) {
            assertTrue(
                "expected $name to be included",
                MdnsProbe.isLocalMulticastCandidate(name, isUp = true, isLoopback = false, isPointToPoint = false, supportsMulticast = true),
            )
        }
        for (name in listOf("rmnet_data0", "ccmni0", "pdp0", "tun0", "v4-rmnet_data0", "dummy0", "lo", "ipsec0")) {
            assertFalse(
                "expected $name to be excluded",
                MdnsProbe.isLocalMulticastCandidate(name, isUp = true, isLoopback = false, isPointToPoint = false, supportsMulticast = true),
            )
        }
        assertFalse(MdnsProbe.isLocalMulticastCandidate("swlan0", isUp = false, isLoopback = false, isPointToPoint = false, supportsMulticast = true))
        assertFalse(MdnsProbe.isLocalMulticastCandidate("swlan0", isUp = true, isLoopback = false, isPointToPoint = true, supportsMulticast = true))
        assertFalse(MdnsProbe.isLocalMulticastCandidate("swlan0", isUp = true, isLoopback = false, isPointToPoint = false, supportsMulticast = false))
    }

    @Test
    fun probesUdpResponderAndExtractsPeerAddress() {
        val responder = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val loopback = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1"))
        val server = Thread {
            try {
                responder.soTimeout = 2000
                val req = DatagramPacket(ByteArray(512), 512)
                responder.receive(req)
                val txId = ((req.data[0].toInt() and 0xFF) shl 8) or (req.data[1].toInt() and 0xFF)
                val reply = buildMacStyleResponse(
                    txId = txId,
                    service = "_clipway._tcp.local",
                    instance = "Test Mac._clipway._tcp.local",
                    host = "test-mac.local",
                    ipv4 = byteArrayOf(10, 160.toByte(), 97, 219.toByte()),
                    includeSrvAndA = true,
                )
                responder.send(DatagramPacket(reply, reply.size, req.address, req.port))
            } catch (_: Exception) {
            } finally {
                responder.close()
            }
        }
        server.start()
        try {
            val discovered = MdnsProbe.probeInterface(
                iface = loopback,
                serviceType = Wire.SERVICE_TYPE,
                timeoutMs = 300,
                targetAddress = InetAddress.getByName("127.0.0.1"),
                targetPort = responder.localPort,
            )
            assertEquals(listOf("10.160.97.219"), discovered.map { it.hostAddress })
        } finally {
            server.join(2500)
        }
    }

    @Test
    fun discoversLiveMacOverMdnsWhenEnabled() {
        assumeTrue(System.getenv("CW_TEST_LIVE_MDNS") == "1")
        val found = runBlocking { MdnsProbe.discover(Wire.SERVICE_TYPE, 800) }
        assertTrue("expected at least one Clipway Mac over mDNS, got $found", found.isNotEmpty())
    }

    private fun buildMacStyleResponse(
        txId: Int,
        service: String,
        instance: String,
        host: String,
        ipv4: ByteArray,
        includeSrvAndA: Boolean,
        ttl: Int = 10,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun writeU32(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun encodeName(name: String): ByteArray {
            val buf = ByteArrayOutputStream()
            for (label in name.split('.')) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                buf.write(bytes.size)
                buf.write(bytes)
            }
            buf.write(0)
            return buf.toByteArray()
        }

        writeU16(txId)
        writeU16(0x8400)  // QR=1, AA=1, RCODE=0
        writeU16(1)  // QDCOUNT
        writeU16(1)  // ANCOUNT
        writeU16(0)  // NSCOUNT
        writeU16(if (includeSrvAndA) 2 else 0)  // ARCOUNT

        val serviceOffset = out.size()
        out.write(encodeName(service))
        writeU16(12)  // PTR
        writeU16(1)   // IN

        // AN: PTR using compression pointer back to Question QNAME
        writeU16(0xC000 or serviceOffset)
        writeU16(12)
        writeU16(1)
        writeU32(ttl)
        val instanceBytes = encodeName(instance)
        writeU16(instanceBytes.size)
        val instanceOffset = out.size()
        out.write(instanceBytes)

        if (includeSrvAndA) {
            // AR 1: SRV pointing back to instance name
            writeU16(0xC000 or instanceOffset)
            writeU16(33)  // SRV
            writeU16(1)
            writeU32(ttl)
            val hostBytes = encodeName(host)
            writeU16(6 + hostBytes.size)
            writeU16(0)  // priority
            writeU16(0)  // weight
            writeU16(Wire.DEFAULT_PORT)
            val hostOffset = out.size()
            out.write(hostBytes)

            // AR 2: A pointing back to host name
            writeU16(0xC000 or hostOffset)
            writeU16(1)  // A
            writeU16(1)
            writeU32(ttl)
            writeU16(4)
            out.write(ipv4)
        }
        return out.toByteArray()
    }
}
