package dev.mseok.clipway

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dev.mseok.clipway.protocol.Wire
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Finds Clipway Macs on local networks through Bonjour, so a changed LAN or tethering
 * address still works. [NsdManager] covers client Wi-Fi; [probe] sends a direct mDNS
 * query on every local multicast interface (including mobile hotspot, USB tethering and
 * Bluetooth tethering, which NsdManager does not browse). The advertisement carries no
 * identifier: every address found is tried, and only the Mac holding the pairing key
 * can complete the handshake.
 */
class MacLocator(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private val found = ConcurrentHashMap<String, String>()  // service name -> IPv4 address
    private val probeMutex = Mutex()
    @Volatile private var probed: List<String> = emptyList()
    @Volatile private var lastProbeNanos = 0L
    private var listener: NsdManager.DiscoveryListener? = null

    fun hosts(): List<String> = (found.values + probed).distinct().take(MAX_HOSTS)

    @Synchronized
    fun start() {
        if (listener != null) return
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                found.remove(info.serviceName)
            }
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        runCatching {
            nsd.discoverServices(Wire.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
            listener = discovery
        }
    }

    @Synchronized
    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        found.clear()
        probed = emptyList()
        lastProbeNanos = 0L
    }

    /** Forces the next [probe] to query the network instead of reusing recent results. */
    fun invalidateProbe() {
        lastProbeNanos = 0L
    }

    /**
     * Queries `_clipway._tcp.local.` directly over UDP multicast on every active local
     * interface (Wi-Fi, hotspot, USB/Bluetooth tethering). Uses an ephemeral source port
     * (RFC 6762 legacy unicast query), so macOS replies by unicast without port 5353 or
     * a multicast lock. Concurrent callers share one probe.
     */
    suspend fun probe(timeoutMs: Long = PROBE_TIMEOUT_MS): List<String> = withContext(Dispatchers.IO) {
        probeMutex.withLock {
            val now = System.nanoTime()
            if (lastProbeNanos != 0L && now - lastProbeNanos < TimeUnit.MILLISECONDS.toNanos(PROBE_CACHE_MS)) {
                return@withLock probed
            }
            val results = MdnsProbe.discover(Wire.SERVICE_TYPE, timeoutMs)
                .filter(::isOnLink)
                .mapNotNull { it.hostAddress }
                .distinct()
                .take(MAX_HOSTS)
            probed = results
            lastProbeNanos = System.nanoTime()
            Log.i(TAG, "mDNS probe: ${results.size} host(s)")
            results
        }
    }

    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo) {
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) {}

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                val addresses = if (Build.VERSION.SDK_INT >= 34) resolved.hostAddresses else listOf(resolved.host)
                // Anyone on the Wi-Fi can answer mDNS. Only addresses on this phone's own
                // subnets are accepted, so an answer cannot point the phone elsewhere.
                val address = addresses.filterIsInstance<Inet4Address>().firstOrNull(::isOnLink) ?: return
                if (found.size < MAX_HOSTS || found.containsKey(resolved.serviceName)) {
                    found[resolved.serviceName] = address.hostAddress ?: return
                }
            }
        }
        runCatching { nsd.resolveService(info, executor, callback) }
    }

    private fun isOnLink(address: Inet4Address): Boolean = MdnsProbe.isOnLink(address)

    private companion object {
        const val TAG = "Clipway"
        const val MAX_HOSTS = 8
        const val PROBE_TIMEOUT_MS = 600L
        const val PROBE_CACHE_MS = 1_500L
    }
}

/**
 * Pure-JVM mDNS PTR probe and DNS packet codec used by [MacLocator] so tethering
 * interfaces (mobile hotspot, USB tethering, Bluetooth PAN) are discovered without
 * depending on Android's [NsdManager].
 */
internal object MdnsProbe {
    const val MDNS_ADDRESS = "224.0.0.251"
    const val MDNS_PORT = 5353

    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_SRV = 33
    private const val CLASS_IN = 1
    private const val MAX_PACKET_BYTES = 4096
    private const val MAX_RECORDS = 64
    private const val MAX_NAME_JUMPS = 16
    private const val MAX_NAME_LENGTH = 255

    private val EXCLUDED_PREFIXES = listOf(
        "rmnet", "ccmni", "pdp", "wwan", "clat", "v4-",
        "tun", "tap", "ppp", "ipsec", "dummy", "epdg", "iwlan", "lo",
    )

    fun isLocalMulticastCandidate(
        name: String,
        isUp: Boolean,
        isLoopback: Boolean,
        isPointToPoint: Boolean,
        supportsMulticast: Boolean,
    ): Boolean {
        if (!isUp || isLoopback || isPointToPoint || !supportsMulticast) return false
        val lower = name.lowercase()
        return EXCLUDED_PREFIXES.none { lower.startsWith(it) }
    }

    /** Builds a standard DNS PTR query for `<serviceType>.local.` (RFC 6762 §6.7). */
    fun buildPtrQuery(txId: Int, serviceType: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        // flags = 0x0000 (query), qd = 1, an = 0, ns = 0, ar = 0
        out.write(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        val fqdn = fqdn(serviceType)
        for (label in fqdn.split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..63) { "bad DNS label length" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        // QTYPE = PTR (12), QCLASS = IN (1)
        out.write(byteArrayOf(0, TYPE_PTR.toByte(), 0, CLASS_IN.toByte()))
        return out.toByteArray()
    }

    /**
     * Extracts responder IPv4 addresses from a DNS response to our PTR query.
     * Untrusted LAN bytes: every offset, count and compression jump is bounded.
     */
    fun parsePtrResponse(
        packet: ByteArray,
        length: Int,
        expectedTxId: Int,
        serviceType: String,
        source: Inet4Address? = null,
    ): List<Inet4Address> {
        if (length < 12 || length > packet.size) return emptyList()
        val txId = u16(packet, 0)
        val flags = u16(packet, 2)
        // Must match our transaction ID, be a response (QR=1), and have no error (RCODE=0).
        if (txId != (expectedTxId and 0xFFFF) || (flags and 0x8000) == 0 || (flags and 0x000F) != 0) {
            return emptyList()
        }
        val qdCount = u16(packet, 4)
        val anCount = u16(packet, 6)
        val nsCount = u16(packet, 8)
        val arCount = u16(packet, 10)
        if (anCount == 0 || qdCount + anCount + nsCount + arCount > MAX_RECORDS) return emptyList()

        var pos = 12
        repeat(qdCount) {
            val (_, next) = readName(packet, length, pos) ?: return emptyList()
            if (next + 4 > length) return emptyList()
            pos = next + 4
        }

        val targetService = fqdn(serviceType).lowercase()
        val instances = LinkedHashSet<String>()
        val srvTargets = HashMap<String, String>()
        val aRecords = HashMap<String, MutableList<Inet4Address>>()

        val totalRr = anCount + nsCount + arCount
        for (index in 0 until totalRr) {
            val (owner, afterName) = readName(packet, length, pos) ?: return emptyList()
            if (afterName + 10 > length) return emptyList()
            val type = u16(packet, afterName)
            val ttl = u32(packet, afterName + 4)
            val rdLength = u16(packet, afterName + 8)
            val rdataStart = afterName + 10
            val rdataEnd = rdataStart + rdLength
            if (rdataEnd > length) return emptyList()

            if (ttl > 0L) {
                val ownerLower = owner.lowercase()
                when {
                    // PTR answers in the Answer section prove this host advertises our service.
                    index < anCount && type == TYPE_PTR && ownerLower == targetService -> {
                        val (instance, end) = readName(packet, length, rdataStart) ?: return emptyList()
                        if (end > rdataEnd) return emptyList()
                        instances.add(instance.lowercase())
                    }
                    type == TYPE_SRV && rdLength >= 7 -> {
                        val (host, end) = readName(packet, length, rdataStart + 6) ?: return emptyList()
                        if (end > rdataEnd) return emptyList()
                        srvTargets[ownerLower] = host.lowercase()
                    }
                    type == TYPE_A && rdLength == 4 -> {
                        val addr = runCatching {
                            InetAddress.getByAddress(packet.copyOfRange(rdataStart, rdataEnd)) as? Inet4Address
                        }.getOrNull()
                        if (addr != null) {
                            aRecords.getOrPut(ownerLower) { mutableListOf() }.add(addr)
                        }
                    }
                }
            }
            pos = rdataEnd
        }

        if (instances.isEmpty()) return emptyList()
        val resolved = LinkedHashSet<Inet4Address>()
        for (instance in instances) {
            val host = srvTargets[instance] ?: continue
            aRecords[host]?.let(resolved::addAll)
        }
        if (resolved.isEmpty() && source != null) {
            resolved.add(source)
        }
        return resolved.toList()
    }

    suspend fun discover(
        serviceType: String,
        timeoutMs: Long,
        targetAddress: InetAddress = InetAddress.getByName(MDNS_ADDRESS),
        targetPort: Int = MDNS_PORT,
    ): List<Inet4Address> = coroutineScope {
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
                .filter { iface ->
                    runCatching {
                        isLocalMulticastCandidate(
                            iface.name, iface.isUp, iface.isLoopback,
                            iface.isPointToPoint, iface.supportsMulticast(),
                        ) && iface.interfaceAddresses.any {
                            val addr = it.address as? Inet4Address ?: return@any false
                            !addr.isLoopbackAddress && it.networkPrefixLength.toInt() in 1..31
                        }
                    }.getOrDefault(false)
                }
                .toList()
        }.getOrDefault(emptyList())

        interfaces.map { iface ->
            async(Dispatchers.IO) {
                probeInterface(iface, serviceType, timeoutMs, targetAddress, targetPort)
            }
        }.awaitAll().flatten().distinct()
    }

    internal fun probeInterface(
        iface: NetworkInterface,
        serviceType: String,
        timeoutMs: Long,
        targetAddress: InetAddress = InetAddress.getByName(MDNS_ADDRESS),
        targetPort: Int = MDNS_PORT,
    ): List<Inet4Address> {
        val txId = Random.nextInt(1, 0x10000)
        val query = buildPtrQuery(txId, serviceType)
        val found = LinkedHashSet<Inet4Address>()
        val socket = runCatching { MulticastSocket() }.getOrNull() ?: return emptyList()
        try {
            socket.networkInterface = iface
            socket.timeToLive = 255
            socket.send(DatagramPacket(query, query.size, targetAddress, targetPort))
            val buffer = ByteArray(MAX_PACKET_BYTES)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remainingMs <= 0L) break
                socket.soTimeout = remainingMs.toInt()
                val reply = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(reply)
                } catch (_: SocketTimeoutException) {
                    break
                }
                val source = reply.address as? Inet4Address
                found.addAll(parsePtrResponse(reply.data, reply.length, txId, serviceType, source))
                if (found.size >= 8) break
            }
        } catch (_: Exception) {
            // One unusable interface must not prevent probing the remaining interfaces.
        } finally {
            runCatching { socket.close() }
        }
        return found.toList()
    }

    fun isOnLink(address: Inet4Address): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .filterNot { it.isLoopback }
            .flatMap { it.interfaceAddresses.asSequence() }
            .any { local ->
                val own = local.address as? Inet4Address ?: return@any false
                if (own == address) return@any false  // this phone itself is never a Mac
                val prefix = local.networkPrefixLength.toInt()
                if (prefix !in 1..31) return@any false
                val mask = -1 shl (32 - prefix)
                toInt(own) and mask == toInt(address) and mask
            }
    }.getOrDefault(false)

    private fun fqdn(serviceType: String): String {
        val trimmed = serviceType.trimEnd('.')
        return if (trimmed.endsWith(".local", ignoreCase = true)) trimmed else "$trimmed.local"
    }

    private fun readName(packet: ByteArray, length: Int, start: Int): Pair<String, Int>? {
        val labels = mutableListOf<String>()
        var pos = start
        var endPos = -1
        var jumps = 0
        var totalLength = 0
        while (pos < length) {
            val len = packet[pos].toInt() and 0xFF
            when {
                len == 0 -> {
                    if (endPos < 0) endPos = pos + 1
                    return labels.joinToString(".") to endPos
                }
                (len and 0xC0) == 0xC0 -> {
                    if (pos + 1 >= length || ++jumps > MAX_NAME_JUMPS) return null
                    val ptr = ((len and 0x3F) shl 8) or (packet[pos + 1].toInt() and 0xFF)
                    if (ptr >= length) return null
                    if (endPos < 0) endPos = pos + 2
                    pos = ptr
                }
                (len and 0xC0) != 0 -> return null
                else -> {
                    pos++
                    if (pos + len > length) return null
                    totalLength += len + 1
                    if (totalLength > MAX_NAME_LENGTH) return null
                    labels.add(String(packet, pos, len, Charsets.UTF_8))
                    pos += len
                }
            }
        }
        return null
    }

    private fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun u32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)

    private fun toInt(address: Inet4Address) =
        address.address.fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF) }
}
