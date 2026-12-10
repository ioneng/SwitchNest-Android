package com.switchnest.android

import android.net.Network
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

internal class FilteredProxy(
    private val address: Inet4Address,
    private val prefix: Int,
    private val hotspotInterface: String,
    private val upstream: Network?,
    private val lan: Network?,
    private val allowlist: ProxyAllowlist,
) : AutoCloseable {
    companion object {
        const val PORT = 8081
    }

    private val peers = HotspotDiscovery.hosts(address.address, prefix).map(InetAddress::getByAddress).toSet()
    private val listener = ServerSocket()
    private val pool = Executors.newFixedThreadPool(4)
    private val slots = Semaphore(4)
    private val sockets = mutableSetOf<Socket>()
    @Volatile private var running = false
    private fun hasRoute() = upstream?.let(NetworkRoutes::isValidatedInternet) == true ||
        lan?.let { NetworkRoutes.isProxyLan(it, hotspotInterface) } == true

    fun isAvailable() = running && !listener.isClosed && hasRoute()

    @Synchronized fun start() {
        check(!running && !listener.isClosed && hasRoute())
        require(address.isSiteLocalAddress)
        try {
            listener.bind(InetSocketAddress(address, PORT), 8)
            running = true
            Thread({ acceptLoop() }, "filtered-proxy-accept").apply { isDaemon = true; start() }
        } catch (e: Exception) { close(); throw e }
    }

    @Synchronized private fun track(s: Socket): Boolean {
        if (!running) {
            runCatching { s.close() }
            return false
        }
        sockets.add(s)
        return true
    }
    @Synchronized private fun release(s: Socket) {
        sockets.remove(s)
        runCatching { s.close() }
    }
    private fun acceptLoop() {
        try {
            while (running) {
                val s = listener.accept()
                if (!track(s)) {
                    continue
                }
                if (s.inetAddress !in peers || !isAvailable()) {
                    release(s)
                    continue
                }
                if (!slots.tryAcquire()) {
                    release(s)
                    continue
                }
                try {
                    pool.execute {
                        try {
                            handle(s)
                        } finally {
                            release(s)
                            slots.release()
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    release(s)
                    slots.release()
                }
            }
        } catch (_: java.io.IOException) {
            close()
        }
    }
    private fun readHeader(s: Socket): String? {
        s.soTimeout = 2500
        val input = s.getInputStream()
        val header = ByteArrayOutputStream()
        val deadline = System.nanoTime() + 5_000_000_000L
        var tail = 0
        while (header.size() < 8192 && System.nanoTime() < deadline) {
            val b = input.read()
            if (b < 0 || b >= 127 || (b < 32 && b != 9 && b != 10 && b != 13)) return null
            header.write(b)
            tail = (tail shl 8) or b
            if (tail == 0x0d0a0d0a) return header.toString("US-ASCII")
        }
        return null
    }
    private fun respond(s: Socket, code: String) {
        val text = if (code == "200 Connection Established") "HTTP/1.1 $code\r\n\r\n"
            else "HTTP/1.1 $code\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        s.getOutputStream().apply { write(text.toByteArray(Charsets.US_ASCII)); flush() }
    }
    private fun deny(s: Socket) {
        runCatching { respond(s, "403 Forbidden") }
    }
    private fun handle(client: Socket) {
        var remote: Socket? = null
        var established = false
        try {
            val header = readHeader(client) ?: return deny(client)
            val target = allowlist.target(header.substringBefore("\r\n")) ?: return deny(client)
            val headers = header.split("\r\n").drop(1).filter { it.isNotEmpty() }
            if (headers.any { line ->
                val key = line.substringBefore(':').trim()
                key.equals("Transfer-Encoding", true) ||
                    (key.equals("Content-Length", true) && line.substringAfter(':').trim() != "0")
            }) {
                return deny(client)
            }
            if (!isAvailable()) {
                respond(client, "503 Service Unavailable")
                return
            }
            val literal = target.address
            val route = if (literal != null && ProxyDestination.privateLanAddress(literal)) {
                if (ProxyDestination.overlaps(address, prefix, literal, 32) ||
                    NetworkInterface.getByInetAddress(literal) != null) {
                    return deny(client)
                }
                lan?.takeIf { NetworkRoutes.isProxyLan(it, hotspotInterface) }
            } else {
                upstream?.takeIf(NetworkRoutes::isValidatedInternet)
            }
            if (route == null) {
                respond(client, "503 Service Unavailable")
                return
            }
            val destination = literal ?: route.getAllByName(target.host).firstOrNull(ProxyDestination::publicIpv4)
                ?: error("No permitted public IPv4 address")
            val socket = route.socketFactory.createSocket()
            remote = socket
            if (!track(socket)) return
            socket.connect(InetSocketAddress(destination, 443), 7000)
            if (!isAvailable()) return
            socket.soTimeout = 120_000
            client.soTimeout = 120_000
            respond(client, "200 Connection Established")
            established = true
            // Never decrypt or modify TLS; the client validates its own certificates.
            val reverse = Thread({
                try { relay(socket, client) } catch (_: Exception) {}
                finally { runCatching { client.close() }; runCatching { socket.close() } }
            }, "filtered-proxy-download").apply { isDaemon = true; start() }
            try { relay(client, socket) } finally {
                runCatching { client.close() }; runCatching { socket.close() }
                reverse.join(1000)
            }
        } catch (_: Exception) {
            if (!established) runCatching { respond(client, "502 Bad Gateway") }
        } finally { remote?.let(::release) }
    }
    private fun relay(source: Socket, target: Socket) {
        val input = source.getInputStream()
        val output = target.getOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (running) {
            val n = input.read(buffer)
            if (n < 0 || !running) {
                break
            }
            output.write(buffer, 0, n)
        }
    }
    @Synchronized override fun close() {
        running = false
        runCatching { listener.close() }
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        pool.shutdownNow()
    }
}
