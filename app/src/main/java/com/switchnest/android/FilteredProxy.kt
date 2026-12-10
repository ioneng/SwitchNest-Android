package com.switchnest.android

import android.net.Network
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

internal class FilteredProxy(
    val address: Inet4Address,
    private val prefix: Int,
    private val debug: ProxyDebugLog,
) : AutoCloseable {
    companion object {
        const val PORT = 8080
    }

    class InternetAccess(
        val hotspotInterface: String,
        val upstream: Network?,
        val lan: Network?,
        val allowlist: ProxyAllowlist,
    ) {
        fun hasRoute() = upstream?.let(NetworkRoutes::isValidatedInternet) == true ||
            lan?.let { NetworkRoutes.isProxyLan(it, hotspotInterface) } == true
    }

    val local = LocalHttpTest.Stats()
    @Volatile private var internet: InternetAccess? = null
    private val tunnels = mutableMapOf<Socket, Socket>()

    @Synchronized fun enableInternet(access: InternetAccess) {
        check(isRunning() && access.hasRoute())
        internet = access
    }

    @Synchronized fun disableInternet() {
        internet = null
        tunnels.forEach { (remote, client) ->
            runCatching { remote.close() }
            runCatching { client.close() }
        }
        tunnels.clear()
    }

    fun internetAvailable() = internet?.hasRoute() == true

    @Synchronized private fun trackTunnel(client: Socket, remote: Socket, access: InternetAccess): Boolean {
        if (!running || internet !== access) return false
        tunnels[remote] = client
        return true
    }

    @Synchronized private fun releaseTunnel(remote: Socket) {
        tunnels.remove(remote)
        runCatching { remote.close() }
    }

    private val peers = HotspotDiscovery.hosts(address.address, prefix).map(InetAddress::getByAddress).toSet()
    private val listener = ServerSocket()
    private val pool = Executors.newFixedThreadPool(4)
    private val slots = Semaphore(4)
    private val sockets = mutableSetOf<Socket>()
    @Volatile private var running = false
    fun isRunning() = running && !listener.isClosed

    @Synchronized fun start() {
        check(!running && !listener.isClosed)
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
                val attempt = if (debug.enabled) debug.begin(s.inetAddress.hostAddress.orEmpty()) else null
                if (!track(s)) {
                    debug.update(attempt, result = ProxyDebugLog.Result.ERROR, detail = "Proxy stopped")
                    continue
                }
                if (s.inetAddress !in peers) {
                    debug.update(attempt, result = ProxyDebugLog.Result.BLOCK, detail = "Outside hotspot subnet")
                    release(s)
                    continue
                }
                if (!slots.tryAcquire()) {
                    debug.update(attempt, result = ProxyDebugLog.Result.ERROR, detail = "Proxy busy")
                    release(s)
                    continue
                }
                try {
                    pool.execute {
                        try {
                            handle(s, attempt)
                        } finally {
                            release(s)
                            slots.release()
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    debug.update(attempt, result = ProxyDebugLog.Result.ERROR, detail = "Proxy stopped")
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
        while (header.size() < 16384 && System.nanoTime() < deadline) {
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
    private fun deny(client: Socket, attempt: ProxyDebugLog.Attempt?, detail: String) {
        debug.update(attempt, result = ProxyDebugLog.Result.BLOCK, detail = detail)
        runCatching { respond(client, "403 Forbidden") }
    }

    private fun handle(client: Socket, attempt: ProxyDebugLog.Attempt?) {
        var remote: Socket? = null
        var established = false
        try {
            val header = readHeader(client) ?: return deny(client, attempt, "Invalid request")
            if (attempt != null) debug.update(attempt, target = proxyLogDestination(header))
            val localReply = LocalHttpTest.reply(header, address.hostAddress.orEmpty())
            if (localReply != null) {
                local.send(client, header, localReply)
                debug.update(attempt, result = ProxyDebugLog.Result.LOCAL, detail = "Local HTTP response")
                return
            }

            val access = internet
            if (access == null) {
                debug.update(attempt, result = ProxyDebugLog.Result.BLOCK, detail = "Filtered internet off")
                respond(client, if (header.startsWith("CONNECT ")) "403 Forbidden" else "404 Not Found")
                return
            }
            val target = access.allowlist.target(header.substringBefore("\r\n"))
                ?: return deny(client, attempt, "Request or destination denied")
            if (header.length > 8192 || header.lineSequence().drop(1).any { line ->
                val key = line.substringBefore(':').trim()
                key.equals("Transfer-Encoding", true) ||
                    (key.equals("Content-Length", true) && line.substringAfter(':').trim() != "0")
            }) {
                return deny(client, attempt, "Request headers or body denied")
            }
            val literal = target.address
            val route = if (literal != null && ProxyDestination.privateLanAddress(literal)) {
                if (ProxyDestination.overlaps(address, prefix, literal, 32) ||
                    NetworkInterface.getByInetAddress(literal) != null) {
                    return deny(client, attempt, "Destination on phone or hotspot")
                }
                access.lan?.takeIf { NetworkRoutes.isProxyLan(it, access.hotspotInterface) }
            } else {
                access.upstream?.takeIf(NetworkRoutes::isValidatedInternet)
            }
            if (route == null) {
                debug.update(attempt, result = ProxyDebugLog.Result.ERROR, detail = "Upstream unavailable")
                respond(client, "503 Service Unavailable")
                return
            }
            val destination = literal ?: route.getAllByName(target.host).firstOrNull(ProxyDestination::publicIpv4)
                ?: error("No permitted public IPv4 address")
            if (attempt != null) debug.update(attempt, upstream = destination.hostAddress)
            val socket = route.socketFactory.createSocket()
            remote = socket
            if (!trackTunnel(client, socket, access)) {
                return deny(client, attempt, "Filtered internet off")
            }
            socket.connect(InetSocketAddress(destination, 443), 7000)
            if (internet !== access || !access.hasRoute()) {
                debug.update(attempt, result = ProxyDebugLog.Result.ERROR, detail = "Upstream unavailable")
                return
            }
            socket.soTimeout = 120_000
            client.soTimeout = 120_000
            respond(client, "200 Connection Established")
            established = true
            debug.update(attempt, result = ProxyDebugLog.Result.PASS, detail = "Tunnel established")
            // Never decrypt or modify TLS; the client validates its own certificates.
            val reverse = Thread({
                try { relay(socket, client) } catch (_: Exception) {}
                finally { runCatching { client.close() }; runCatching { socket.close() } }
            }, "filtered-proxy-download").apply { isDaemon = true; start() }
            try { relay(client, socket) } finally {
                runCatching { client.close() }; runCatching { socket.close() }
                reverse.join(1000)
            }
        } catch (e: Exception) {
            if (!established) {
                val detail = when (e) {
                    is UnknownHostException -> "DNS lookup failed"
                    is SocketTimeoutException -> "Connection timed out"
                    else -> "Connection failed (${e.javaClass.simpleName})"
                }
                debug.update(attempt, result = ProxyDebugLog.Result.ERROR, detail = detail)
                runCatching { respond(client, "502 Bad Gateway") }
            }
        } finally { remote?.let(::releaseTunnel) }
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
        disableInternet()
        runCatching { listener.close() }
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        pool.shutdownNow()
    }
}

// Extract only the destination, including from rejected requests. Never log request paths or headers.
internal fun proxyLogDestination(header: String): String? {
    val line = header.substringBefore("\r\n").split(' ', limit = 3)
    if (line.size < 2) return null
    val raw = when {
        line[0].equals("CONNECT", ignoreCase = true) -> line[1]
        line[1].startsWith('/') -> header.lineSequence().drop(1).firstNotNullOfOrNull { value ->
            value.substringAfter(':', "").trim().takeIf { value.substringBefore(':').equals("Host", ignoreCase = true) }
        } ?: return null
        else -> runCatching { URI(line[1]).rawAuthority }.getOrNull()?.takeUnless { '@' in it } ?: return null
    }
    val host = if (raw.startsWith('[')) raw.substringAfter('[').substringBefore(']') else raw.substringBefore(':')
    return host.takeIf { it.length in 1..253 && it.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in ".-:" } }
        ?.lowercase(java.util.Locale.ROOT)
}
