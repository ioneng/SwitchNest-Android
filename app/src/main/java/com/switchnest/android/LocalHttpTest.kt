package com.switchnest.android

import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object LocalHttpTest {
    private val hosts = setOf(
        "ctest.cdn.nintendo.net", "ctest.p01.ctest.srv.nintendo.net",
        "ctest-dl-lp1.cdn.nintendo.net", "ctest-ul-lp1.cdn.nintendo.net",
        "api.p01.lp1.ctest.srv.nintendo.net", "api-ipv6.p01.lp1.ctest.srv.nintendo.net",
        "conntest.nintendowifi.net",
    )

    data class Reply(val body: String, val contentType: String, val compatibility: Boolean)

    fun reply(header: String, address: String): Reply? {
        val line = header.substringBefore("\r\n")
        val host = header.lineSequence().drop(1).firstOrNull { it.substringBefore(':').equals("Host", true) }
            ?.substringAfter(':')?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(":80")?.removeSuffix(":${FilteredProxy.PORT}")
        val method = line.substringBefore(' ')
        if (host in hosts && method in setOf("GET", "HEAD", "POST")) {
            return if (host == "conntest.nintendowifi.net") {
                Reply("<html><head><title>HTML Page</title></head><body>This is test.html page</body></html>",
                    "text/html; charset=utf-8", true)
            } else Reply("ok", "text/plain", true)
        }
        if (line.startsWith("GET / ") && host == address) {
            return Reply("<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>SwitchNest</title></head><body style=\"background:white;color:#167342;font-family:sans-serif;padding:24px\"><h1>Connection Successful</h1><p>SwitchNest local HTTP test passed.</p><p>Internet isolation is not verified by this test.</p></body></html>",
                "text/html; charset=utf-8", false)
        }
        return null
    }

    class Stats {
        val requests = AtomicInteger()
        val received = AtomicLong()
        val sent = AtomicLong()
        @Volatile var lastClient = "none"
            private set
        @Volatile var lastError = "none"
            private set

        fun send(socket: Socket, header: String, reply: Reply) {
            lastClient = socket.inetAddress.hostAddress.orEmpty()
            received.addAndGet(header.length.toLong())
            val body = reply.body.toByteArray(Charsets.UTF_8)
            val metadata = buildString {
                append("HTTP/1.1 200 OK\r\nContent-Type: ${reply.contentType}\r\n")
                if (reply.compatibility) append("X-Organization: Nintendo\r\n")
                append("Content-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            try {
                val hasBody = !header.startsWith("HEAD ")
                socket.getOutputStream().apply {
                    write(metadata)
                    if (hasBody) write(body)
                    flush()
                }
                sent.addAndGet(metadata.size.toLong() + if (hasBody) body.size else 0)
                requests.incrementAndGet()
                socket.shutdownOutput()
                socket.soTimeout = 500
                val input = socket.getInputStream()
                val deadline = System.nanoTime() + 500_000_000L
                runCatching {
                    repeat(4096) { if (System.nanoTime() >= deadline || input.read() < 0) return@runCatching }
                }
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName
                throw e
            }
        }
    }
}
