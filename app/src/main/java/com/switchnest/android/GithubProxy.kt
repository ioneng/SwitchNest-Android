package com.switchnest.android

import android.net.Network
import java.io.ByteArrayOutputStream
import java.net.*
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Explicit, non-intercepting HTTPS CONNECT proxy. No IP forwarding or DNS
 * changes. Only for a verified isolated LocalOnlyHotspot and test clients.
 */
class GithubProxy(
    private val address: Inet4Address,
    private val prefix: Int,
    private val upstream: Network,
    private val port: Int = 8081
) : AutoCloseable {
    private val listener = ServerSocket()
    private val pool = Executors.newFixedThreadPool(4)
    private val slots = Semaphore(4)
    private val sockets = mutableSetOf<Socket>()
    private val permitted = AtomicInteger()
    private val denied = AtomicInteger()
    private val bytes = AtomicLong()
    @Volatile private var running = false
    @Volatile private var last = "No requests"
    fun networkAvailable() = NetworkRoutes.isValidatedInternet(upstream)
    fun isRunning() = running && !listener.isClosed
    fun status() = "Proxy listening at ${address.hostAddress}:$port\nAllowed: ${permitted.get()} | Denied: ${denied.get()} | Relayed bytes: ${bytes.get()}\nLast: $last"

    @Synchronized fun start() {
        check(!running && !listener.isClosed && networkAvailable())
        require(address.isSiteLocalAddress && prefix in 24..30)
        try {
            listener.bind(InetSocketAddress(address, port), 8)
            running = true
            Thread({ acceptLoop() }, "github-proxy-accept").apply { isDaemon = true; start() }
        } catch (e: Exception) { close(); throw e }
    }

    @Synchronized private fun track(s: Socket): Boolean {
        if (!running) { runCatching { s.close() }; return false }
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
                if (!track(s)) continue
                val peer = s.inetAddress
                if (peer !is Inet4Address || !HotspotDiscovery.hosts(address.address, prefix).any { it.contentEquals(peer.address) }) {
                    denied.incrementAndGet()
                    last = "Denied non-hotspot peer"
                    release(s)
                    continue
                }
                if (!slots.tryAcquire()) { release(s); continue }
                try {
                    pool.execute {
                        try { handle(s) } finally { release(s); slots.release() }
                    }
                } catch (_: Exception) { release(s); slots.release() }
            }
        } catch (_: Exception) { if (running) close() }
    }
    private fun readHeader(s: Socket): String? {
        s.soTimeout = 2500
        val input = s.getInputStream()
        val header = ByteArrayOutputStream()
        val deadline = System.nanoTime() + 5_000_000_000L
        var tail = 0
        while (header.size() < 8192 && System.nanoTime() < deadline) {
            val b = input.read()
            if (b < 0 || b > 127 || (b < 32 && b !in setOf(9, 10, 13))) return null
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
        denied.incrementAndGet()
        // Do not log arbitrary client strings or URLs.
        last = "Denied: destination or request not allowed"
        runCatching { respond(s, "403 Forbidden") }
    }
    private fun handle(client: Socket) {
        var remote: Socket? = null
        var established = false
        try {
            val header = readHeader(client) ?: return deny(client)
            val host = GithubProxyPolicy.target(header.substringBefore("\r\n")) ?: return deny(client)
            val headers = header.split("\r\n").drop(1).filter { it.isNotEmpty() }
            if (headers.any { line ->
                val key = line.substringBefore(':').trim()
                key.equals("Transfer-Encoding", true) ||
                    (key.equals("Content-Length", true) && line.substringAfter(':').trim() != "0")
            }) return deny(client)
            if (!networkAvailable() || !running) {
                respond(client, "503 Service Unavailable"); return
            }
            val destination = upstream.getAllByName(host).firstOrNull(GithubProxyPolicy::publicIpv4)
                ?: error("No permitted public IPv4 address")
            val socket = upstream.socketFactory.createSocket()
            remote = socket
            if (!track(socket)) return
            socket.connect(InetSocketAddress(destination, 443), 7000)
            if (!networkAvailable() || !running) return
            socket.soTimeout = 120_000
            client.soTimeout = 120_000
            respond(client, "200 Connection Established")
            established = true
            permitted.incrementAndGet()
            last = "Allowed: $host:443"
            // Never decrypt or modify TLS; the client validates its own certificates.
            val reverse = Thread({
                try { relay(socket, client) } catch (_: Exception) {}
                finally { runCatching { client.close() }; runCatching { socket.close() } }
            }, "github-proxy-download").apply { isDaemon = true; start() }
            try { relay(client, socket) } finally {
                runCatching { client.close() }; runCatching { socket.close() }
                reverse.join(1000)
            }
        } catch (e: Exception) {
            last = "Connection ended: ${e.javaClass.simpleName}"
            if (!established) runCatching { respond(client, "502 Bad Gateway") }
        } finally { remote?.let(::release) }
    }
    private fun relay(source: Socket, target: Socket) {
        val input = source.getInputStream()
        val output = target.getOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (running && networkAvailable()) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            output.flush()
            bytes.addAndGet(n.toLong())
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
