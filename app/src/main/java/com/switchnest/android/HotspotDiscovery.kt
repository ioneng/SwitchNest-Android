package com.switchnest.android
import java.net.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object HotspotDiscovery {
    fun interfaces(): List<Pair<String, InterfaceAddress>> = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { iface -> iface.interfaceAddresses.map { iface.name to it } }
        .filter { (_, entry) -> entry.address is Inet4Address && entry.address.isSiteLocalAddress && entry.networkPrefixLength.toInt() in 24..30 }
    fun key(entry: Pair<String, InterfaceAddress>) = "${entry.first}:${entry.second.address.hostAddress}/${entry.second.networkPrefixLength}"
    fun candidates(before: Set<String>): List<InterfaceAddress> = interfaces()
        .filter { key(it) !in before && !it.first.startsWith("rmnet") && !it.first.startsWith("tun") && !it.first.startsWith("eth") }
        .map { it.second }
    fun hosts(ip: ByteArray, prefix: Int): List<ByteArray> {
        require(ip.size == 4 && prefix in 24..30)
        val last = ip[3].toInt() and 255
        val size = 1 shl (32 - prefix)
        val base = last and (256 - size)
        return (base + 1 until base + size - 1).filter { it != last }.map { n -> ip.clone().apply { this[3] = n.toByte() } }
    }
    fun findEndpoints(iface: InterfaceAddress, active: () -> Boolean): List<Pair<String, Int>> {
        val source = iface.address
        val network = NetworkRoutes.wifi(source)
        val pool = Executors.newFixedThreadPool(16)
        try {
            val tasks = hosts(source.address, iface.networkPrefixLength.toInt()).map { raw ->
                java.util.concurrent.Callable {
                    if (!active()) return@Callable null
                    listOf(1337, 5000).firstNotNullOfOrNull { port -> if (!active()) null else runCatching {
                        val target = InetAddress.getByAddress(raw)
                        (network?.socketFactory?.createSocket() ?: Socket()).use { socket ->
                            socket.bind(InetSocketAddress(source, 0))
                            socket.connect(InetSocketAddress(target, port), 800)
                            socket.soTimeout = 1200
                            val input = socket.getInputStream()
                            val banner = ByteArray(3)
                            java.io.DataInputStream(input).readFully(banner)
                            if (String(banner, Charsets.US_ASCII) == "220") target.hostAddress?.let { it to port } else null
                        }
                    }.getOrNull() }
                }
            }
            return pool.invokeAll(tasks, 45, TimeUnit.SECONDS).mapNotNull { runCatching { it.get() }.getOrNull() }
        } finally { pool.shutdownNow() }
    }
}
