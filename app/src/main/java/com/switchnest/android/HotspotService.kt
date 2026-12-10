package com.switchnest.android
import android.app.*
import android.content.*
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.os.*
import java.net.*
import androidx.compose.runtime.*

internal enum class WifiDirectBand(val label: String, val platformBand: Int) {
    TWO_GHZ("2.4 GHz", WifiP2pConfig.GROUP_OWNER_BAND_2GHZ),
    AUTO("Auto", WifiP2pConfig.GROUP_OWNER_BAND_AUTO),
    FIVE_GHZ("5 GHz", WifiP2pConfig.GROUP_OWNER_BAND_5GHZ);

    fun acceptsFrequency(mhz: Int): Boolean = this != FIVE_GHZ || mhz in 4900 until 5900

    companion object {
        const val PREF_KEY = "wifi_direct_band"
        fun fromPreference(value: String?): WifiDirectBand = entries.firstOrNull { it.name == value } ?: TWO_GHZ
    }
}

internal fun matchesDirectGroup(
    expectedName: String,
    expectedPassphrase: String,
    isGroupOwner: Boolean,
    interfaceName: String?,
    networkName: String?,
    passphrase: String?,
): Boolean =
    isGroupOwner && !interfaceName.isNullOrBlank() && expectedName.isNotBlank() &&
        expectedPassphrase.isNotBlank() && networkName == expectedName && passphrase == expectedPassphrase

class HotspotService : Service() {
    companion object {
        internal val proxyDebugLog = ProxyDebugLog()
        internal const val RESTORE_DIRECT = "RESTORE_DIRECT"
        internal const val DIRECT_GROUP_OWNED = "direct_group_owned"
        var instance by mutableStateOf<HotspotService?>(null)
            private set
    }
    private var destroyed = false
    private var before = emptySet<String>()
    @Volatile private var directInterface: String? = null
    private fun candidates() = if (direct) directInterface?.let { name -> HotspotDiscovery.interfaces().filter { it.first == name }.map { it.second } }.orEmpty() else HotspotDiscovery.candidates(before)
    private var retries = 0
    private var missingSamples = 0
    private var groupCheckPending = false
    private var httpWanted = true
    private val health = object : Runnable {
        override fun run() {
            if (destroyed || ui.state != HotspotState.ACTIVE) return
            val token = generation
            val oldIp = hotspotIp
            detectHotspotIp()
            val listenerAddressChanged = http?.let { it.address.hostAddress != hotspotIp } == true
            if (proxyActive && (listenerAddressChanged || !proxyNetworkAvailable())) {
                stopProxy("Filtered internet turned off because the network changed")
            }
            if (oldIp != hotspotIp || listenerAddressChanged) {
                detectedEndpoint = null
                stopHttp()
                stopDns()
            }
            missingSamples = if (hotspotIp.isEmpty()) missingSamples + 1 else 0
            if (missingSamples >= 4) {
                recover("Hotspot interface lost; attempting bounded recovery")
                return
            }
            if (httpWanted && hotspotIp.isNotEmpty() && http == null) startHttp()
            if (direct && !groupCheckPending) checkDirectHealth(token)
            if (token == generation && ui.state == HotspotState.ACTIVE) ticker.postDelayed(this,3000)
        }
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun checkDirectHealth(token: Int) {
        if (!hasDirectPermission()) { directPermissionError(); return }
        val manager = p2p ?: return
        val ch = channel ?: return
        groupCheckPending = true
        try {
            manager.requestGroupInfo(ch) { group ->
                if (token != generation || destroyed) return@requestGroupInfo
                groupCheckPending = false
                if (group == null || group.`interface` != directInterface ||
                    !matchesDirectGroup(ui.ssid, ui.password, group.isGroupOwner, group.`interface`, group.networkName, group.passphrase)
                ) {
                    ownsGroup = false
                    recover("Wi-Fi Direct group lost; attempting bounded recovery")
                }
            }
        } catch (e: SecurityException) { directPermissionError() }
    }
    private fun beginHealth() {
        missingSamples = 0
        groupCheckPending = false
        ticker.removeCallbacks(health)
        ticker.postDelayed(health,3000)
    }
    private val retry = Runnable { if (!destroyed && ui.state == HotspotState.ERROR) startHotspot() }
    private fun recover(message: String) {
        stopHotspot()
        ui = HotspotUi(HotspotState.ERROR, message = message)
        if (retries < 1) { retries++; ticker.postDelayed(retry, 2000) }
    }
    var ui by mutableStateOf(HotspotUi())
        private set
    @Volatile private var direct = false
    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var ownsGroup = false
    private fun hasDirectPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.NEARBY_WIFI_DEVICES else android.Manifest.permission.ACCESS_FINE_LOCATION
        return checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    private fun directPermissionError() {
        stopHotspot()
        ui = HotspotUi(HotspotState.ERROR, message = "Wi-Fi Direct permission unavailable")
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun startDirect(token: Int, band: WifiDirectBand, restoreOnly: Boolean = false, attempt: Int = 0) {
        if (!hasDirectPermission()) { directPermissionError(); return }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled) { ui = HotspotUi(HotspotState.ERROR, message = "Enable Wi-Fi on your phone, then retry. Mobile data may remain enabled for client isolation testing."); return }
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT)) { ui = HotspotUi(HotspotState.ERROR, message = "Wi-Fi Direct unsupported; select AndroidShare"); return }
        if (band == WifiDirectBand.FIVE_GHZ && !wifi.is5GHzBandSupported) {
            ui = HotspotUi(HotspotState.ERROR, message = "This phone does not support 5 GHz Wi-Fi. Choose Auto or 2.4 GHz.")
            return
        }
        val prefs = getSharedPreferences("hotspot", MODE_PRIVATE)
        val name = prefs.getString("ssid", "DIRECT-SN-SwitchNest")!!
        val password = prefs.getString("password", "")!!
        require(name.matches(Regex("DIRECT-[A-Za-z0-9]{2}-.+")) && name.toByteArray().size <= 32 && password.length in 8..63 && password.all { it.code in 32..126 }) { "Invalid Wi-Fi Direct credentials" }
        val manager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel?.close()
        val ch = manager.initialize(this, mainLooper, null) ?: error("Wi-Fi Direct unavailable")
        p2p = manager
        channel = ch
        val config = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(password).setGroupOperatingBand(band.platformBand).build()
        try { manager.requestGroupInfo(ch) { existing ->
            if (token != generation) return@requestGroupInfo
            if (existing != null && matchesDirectGroup(name, password, existing.isGroupOwner, existing.`interface`, existing.networkName, existing.passphrase)) {
                ownsGroup = true
                activateDirect(existing, token, band)
                return@requestGroupInfo
            }
            if (restoreOnly) {
                prefs.edit().remove(DIRECT_GROUP_OWNED).apply()
                stopSelf()
                return@requestGroupInfo
            }
            if (existing != null) {
                ui = HotspotUi(HotspotState.ERROR, message = "Another Wi-Fi Direct group is active. Disconnect it first.")
                return@requestGroupInfo
            }
            if (!hasDirectPermission()) { directPermissionError(); return@requestGroupInfo }
            try { manager.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                override fun onFailure(reason: Int) {
                    if (token != generation) return
                    if (reason == WifiP2pManager.BUSY && attempt < 2) {
                        ui = HotspotUi(HotspotState.STARTING, message = "Wi-Fi Direct busy; retry ${attempt + 1}/2")
                        ticker.postDelayed({ if (token == generation && !destroyed) startDirect(token, band, attempt = attempt + 1) }, 2000L * (attempt + 1))
                    } else {
                        val detail = when (reason) {
                            WifiP2pManager.BUSY -> "Wi-Fi Direct busy; enable Wi-Fi, disable mobile hotspot and retry"
                            WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported; select AndroidShare"
                            else -> "Wi-Fi Direct failed: $reason"
                        }
                        val message = if (band == WifiDirectBand.FIVE_GHZ)
                            "Could not start Wi-Fi Direct on 5 GHz. $detail. Try Auto or 2.4 GHz."
                        else detail
                        ui = HotspotUi(HotspotState.ERROR, message = message)
                    }
                }
                override fun onSuccess() {
                    if (token != generation) return
                    ownsGroup = true
                    pollDirect(token, band, 12)
                }
            }) } catch (e: SecurityException) { directPermissionError() }
        } } catch (e: SecurityException) { directPermissionError() }
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun pollDirect(token: Int, band: WifiDirectBand, remaining: Int) {
        if (token != generation) return
        val manager = p2p ?: return
        val ch = channel ?: return
        if (!hasDirectPermission()) { directPermissionError(); return }
        try { manager.requestGroupInfo(ch) { group ->
            if (token != generation) return@requestGroupInfo
            if (group != null && group.isGroupOwner) {
                activateDirect(group, token, band)
            } else if (remaining > 0) ticker.postDelayed({ pollDirect(token, band, remaining - 1) }, 500)
            else { stopHotspot(); ui = HotspotUi(HotspotState.ERROR, message = "Wi-Fi Direct group not ready") }
        } } catch (e: SecurityException) { directPermissionError() }
    }
    private fun activateDirect(group: WifiP2pGroup, token: Int, band: WifiDirectBand) {
        val frequency = group.frequency
        if (!band.acceptsFrequency(frequency)) {
            stopHotspot()
            ui = HotspotUi(HotspotState.ERROR, message = "Could not confirm a 5 GHz Wi-Fi Direct group. Try Auto or 2.4 GHz.")
            return
        }
        directInterface = group.`interface`
        getSharedPreferences("hotspot", MODE_PRIVATE).edit().putBoolean(DIRECT_GROUP_OWNED, true).apply()
        ui = HotspotUi(HotspotState.ACTIVE, group.networkName.orEmpty(), group.passphrase.orEmpty(),
            "Wi-Fi Direct active; client internet isolation unverified", frequency.takeIf { it > 0 })
        retryDetection(token, 10)
        beginHealth()
    }
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var generation = 0
    var detectedEndpoint by mutableStateOf<Pair<String, Int>?>(null)
        private set
    var hotspotIp by mutableStateOf("")
        private set
    fun discoverSwitch() {
        if (checking || ui.state != HotspotState.ACTIVE) return
        checking = true
        val token = generation
        detectedEndpoint = null
        diagnostics = "Searching hotspot for FTP servers..."
        Thread {
            val result = runCatching { HotspotDiscovery.findEndpoints(candidates().singleOrNull() ?: error("Unique hotspot interface not identified")) { token == generation } }
            ticker.post {
                if (token == generation && !destroyed) {
                    val found = result.getOrDefault(emptyList())
                    detectedEndpoint = found.singleOrNull()
                    diagnostics = result.fold({ if (it.isEmpty()) "No FTP server found" else "FTP candidates: ${it.joinToString { (host, port) -> "$host:$port" }} (identity unverified)" }, { it.message ?: "Discovery failed" })
                    checking = false
                }
            }
        }.start()
    }
    private fun retryDetection(token: Int, remaining: Int) {
        if (token != generation || destroyed || ui.state != HotspotState.ACTIVE) return
        detectHotspotIp()
        if (httpWanted && hotspotIp.isNotEmpty() && http == null) startHttp()
        if ((hotspotIp.isEmpty() || http == null) && remaining > 0) ticker.postDelayed({ retryDetection(token, remaining - 1) }, 750)
    }
    fun detectHotspotIp() {
        hotspotIp = runCatching { candidates().singleOrNull()?.address?.hostAddress.orEmpty() }.getOrDefault("")
        if (hotspotIp.isEmpty()) diagnostics = "Unique hotspot IPv4 not identified; automatic discovery unavailable"
        else if (diagnostics.startsWith("Unique hotspot IPv4")) diagnostics = "Hotspot IPv4 detected: $hotspotIp"
    }
    var diagnostics by mutableStateOf("Not checked")
        private set
    var checking by mutableStateOf(false)
        private set
    private var http: FilteredProxy? = null
    var httpStatus by mutableStateOf("Local HTTP test stopped")
        private set
    private val refreshHttp = object : Runnable {
        override fun run() {
            val test = http ?: return
            if (!test.isRunning()) { startHttp(); return }
            val stats = test.local
            httpStatus = "Open http://$hotspotIp:${FilteredProxy.PORT}/ on a connected client.\nLocal replies: ${stats.requests.get()}\nLast client: ${stats.lastClient}\nReceived: ${stats.received.get()} bytes, sent: ${stats.sent.get()} bytes\nLast HTTP error: ${stats.lastError}"
            ticker.postDelayed(this, 1000)
        }
    }
    fun pauseHttp() { httpWanted = false; stopHttp() }
    fun resumeHttp() { httpWanted = true; startHttp() }
    fun stopHttp() {
        if (proxyActive) stopProxy()
        ticker.removeCallbacks(refreshHttp)
        http?.close()
        http = null
        httpStatus = "Local HTTP test stopped"
    }
    fun startHttp() {
        if (ui.state != HotspotState.ACTIVE) return
        stopHttp()
        try {
            val iface = candidates().singleOrNull() ?: error("Unique hotspot address unavailable")
            val address = iface.address as Inet4Address
            hotspotIp = address.hostAddress.orEmpty()
            if (diagnostics.startsWith("Unique hotspot IPv4")) diagnostics = "Hotspot IPv4 detected: $hotspotIp"
            val test = FilteredProxy(address, iface.networkPrefixLength.toInt(), proxyDebugLog).apply { start() }
            http = test
            refreshHttp.run()
        } catch (e: Exception) { httpStatus = "HTTP test unavailable: ${e.message}" }
    }
    var proxyActive by mutableStateOf(false)
        private set
    var proxyStatus by mutableStateOf("Filtered internet is off")
        private set

    private fun proxyInterface(): InterfaceAddress {
        check(ui.state == HotspotState.ACTIVE && direct && ownsGroup) { "Start the SwitchNest Wi-Fi Direct hotspot first" }
        val name = checkNotNull(directInterface)
        val link = candidates().singleOrNull() ?: error("Wi-Fi Direct address unavailable")
        val overlaps = NetworkInterface.getNetworkInterfaces().toList().any { iface ->
            iface.isUp && iface.name != name && iface.interfaceAddresses.any { other ->
                ProxyDestination.overlaps(link, other)
            }
        }
        check(!overlaps) { "Another phone interface overlaps the hotspot subnet" }
        return link
    }

    private fun proxyNetworkAvailable(): Boolean =
        http?.internetAvailable() == true && runCatching { proxyInterface() }.isSuccess

    fun startProxy(rules: String) {
        if (proxyActive) return
        try {
            val link = proxyInterface()
            val allowlist = ProxyAllowlist.parse(rules)
            val interfaceName = checkNotNull(directInterface)
            val upstream = NetworkRoutes.proxyUpstream(interfaceName)
            val lan = NetworkRoutes.proxyLan(interfaceName)
            check(upstream != null || lan != null) { "No Wi-Fi or validated internet connection" }
            if (http?.isRunning() != true || http?.address != link.address) {
                httpWanted = true
                startHttp()
            }
            val server = checkNotNull(http?.takeIf { it.address == link.address }) { "Hotspot proxy unavailable" }
            server.enableInternet(FilteredProxy.InternetAccess(interfaceName, upstream, lan, allowlist))
            proxyActive = true
            proxyStatus = "Filtered internet is on"
            getSharedPreferences("filtered_proxy", MODE_PRIVATE).edit().putString("allowlist", rules).apply()
        } catch (e: Exception) {
            stopProxy(e.message ?: "Unable to turn on filtered internet")
        }
    }

    fun stopProxy(status: String = "Filtered internet is off") {
        http?.disableInternet()
        proxyActive = false
        proxyStatus = status
    }

    private var dns: DnsService? = null
    var dnsStatus by mutableStateOf("DNS stopped")
        private set
    private val ticker = Handler(Looper.getMainLooper())
    private val refreshDns = object : Runnable {
        override fun run() {
            val service = dns ?: return
            dnsStatus = if (service.isRunning()) "DNS listening; replies: ${service.requests.get()} (routing unverified)" else "DNS listener stopped unexpectedly"
            if (service.isRunning()) ticker.postDelayed(this, 1000)
        }
    }
    fun stopDns() {
        ticker.removeCallbacks(refreshDns)
        dns?.close()
        dns = null
        dnsStatus = "DNS stopped"
    }
    fun startDns(ip: String) {
        if (ui.state != HotspotState.ACTIVE) return
        stopDns()
        try {
            val parts = ip.split('.')
            require(parts.size == 4 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 })
            val address = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()) as Inet4Address
            val iface = NetworkInterface.getByInetAddress(address)
            require(iface != null && iface.isUp && !iface.isLoopback && address.isSiteLocalAddress)
            // Do not expose the resolver on an ordinary upstream interface.
            require(candidates().any { it.address == address }) { "Address not identified as a new hotspot interface: ${iface.name}" }
            val service = DnsService(address)
            service.start()
            dns = service
            refreshDns.run()
        } catch (e: Exception) { dnsStatus = if (e.message.orEmpty().contains("EACCES") || e is SecurityException) "Custom DNS blocked by Android permissions. Hotspot remains local-only; system DNS behavior unverified." else "DNS unavailable: ${e.javaClass.simpleName}: ${e.message.orEmpty()}" }
    }
    fun checkNetwork() {
        if (checking || ui.state != HotspotState.ACTIVE) return
        checking = true
        val token = generation
        Thread {
            val result = runCatching {
                val addresses = HotspotDiscovery.interfaces().map { HotspotDiscovery.key(it) + if (HotspotDiscovery.key(it) in before) " (pre-existing)" else " (new)" }
                val hotspot = candidates().singleOrNull()?.address?.hostAddress ?: "unconfirmed"
                val port = runCatching { DatagramSocket(null).use { it.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 53)) } }.isSuccess
                val localDns = candidates().singleOrNull()?.address?.let { gateway ->
                    var query = byteArrayOf(0x53, 0x4e, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 10) +
                        "switchnest".toByteArray(Charsets.US_ASCII) + byteArrayOf(7) +
                        "invalid".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0, 1, 0, 1)
                    fun describe(reply: ByteArray, length: Int): String {
                        require(length >= 12 && reply[0] == query[0] && reply[1] == query[1] && (reply[2].toInt() and 128) != 0)
                        val code = reply[3].toInt() and 15
                        val name = when (code) { 0 -> "NOERROR"; 1 -> "FORMERR"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"; 4 -> "NOTIMP"; 5 -> "REFUSED"; else -> "OTHER" }
                        val answers = ((reply[6].toInt() and 255) shl 8) or (reply[7].toInt() and 255)
                        val ra = (reply[3].toInt() and 128) != 0
                        return "RCODE $code ($name), answers: $answers, RA=$ra"
                    }
                    fun udpProbe() = runCatching {
                        DatagramSocket(null).use { socket ->
                            socket.bind(InetSocketAddress(gateway, 0))
                            socket.connect(gateway, 53)
                            socket.soTimeout = 1200
                            socket.send(DatagramPacket(query, query.size))
                            val reply = DatagramPacket(ByteArray(512), 512)
                            socket.receive(reply)
                            describe(reply.data, reply.length)
                        }
                    }.getOrElse { it.javaClass.simpleName }
                    fun tcpProbe() = runCatching {
                        Socket().use { socket ->
                            socket.bind(InetSocketAddress(gateway, 0))
                            socket.connect(InetSocketAddress(gateway, 53), 1200)
                            socket.soTimeout = 1200
                            val output = java.io.DataOutputStream(socket.getOutputStream())
                            output.writeShort(query.size)
                            output.write(query)
                            output.flush()
                            val input = java.io.DataInputStream(socket.getInputStream())
                            val size = input.readUnsignedShort()
                            require(size in 12..4096)
                            val reply = ByteArray(size)
                            input.readFully(reply)
                            describe(reply, size)
                        }
                    }.getOrElse { it.javaClass.simpleName }
                    val udp = udpProbe()
                    val tcp = tcpProbe()
                    query[2] = 1 // RD: request recursion, reserved .invalid name only
                    query[1] = 0x4f
                    val udpRecursive = udpProbe()
                    val tcpRecursive = tcpProbe()
                    query = byteArrayOf(0x53, 0x50, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7) +
                        "example".toByteArray(Charsets.US_ASCII) + byteArrayOf(3) +
                        "com".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0, 1, 0, 1)
                    val normalUdp = udpProbe()
                    val normalTcp = tcpProbe()
                    val tcpBind = runCatching { java.net.ServerSocket().use { it.bind(InetSocketAddress(gateway, 53)) } }.fold({ "available" }, { "${it.javaClass.simpleName}: ${it.message}" })
                    val udpBind = runCatching { DatagramSocket(null).use { it.bind(InetSocketAddress(gateway, 53)) } }.fold({ "available" }, { "${it.javaClass.simpleName}: ${it.message}" })
                    "Gateway UDP DNS (RD=0): $udp\nGateway TCP DNS (RD=0): $tcp\nGateway UDP DNS (RD=1): $udpRecursive\nGateway TCP DNS (RD=1): $tcpRecursive\nGateway example.com UDP (RD=0): $normalUdp\nGateway example.com TCP (RD=0): $normalTcp\nGateway UDP 53 bind: $udpBind\nGateway TCP 53 bind: $tcpBind\nNormal-name probe requests no recursion; system behavior is not controlled by app.\nHost-side probe only; client DNS routing unverified."
                } ?: "Local DNS probes skipped: gateway unconfirmed"
                "${if (direct) "Wi-Fi Direct group" else "Local-only hotspot API"} active; client internet isolation requires external test.\nHotspot IPv4: $hotspot\nLocal IPv4 candidates: ${addresses.joinToString().ifEmpty { "none" }}\nUDP 53 loopback bind: ${if (port) "available" else "unavailable"}. Hotspot DNS routing not verified.\n$localDns\nClient test: disconnect console, disable client cellular data and VPN/proxy, keep host 5G on, verify local HTTP and direct IPv4/IPv6 external connectivity separately. Failed DNS alone is not proof of isolation. Console association and FTP must be tested independently of the internet check.\nNintendo check: ctest.p01.ctest.srv.nintendo.net (not queried; console test required). Custom DNS requires port 53; no upstream fallback."
            }.getOrElse { "Diagnostics unavailable: ${it.javaClass.simpleName}" }
            ticker.post { if (token == generation && !destroyed) { diagnostics = result; checking = false } }
        }.start()
    }
    fun checkFtp(ip: String, port: Int) {
        if (checking || ui.state != HotspotState.ACTIVE) return
        if (port !in 1..65535) { diagnostics = "Invalid FTP port"; return }
        val parts = ip.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || it.any { ch -> ch !in '0'..'9' } || (it.toIntOrNull() ?: -1) !in 0..255 }) { diagnostics = "Enter a valid IPv4 address"; return }
        val address = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
        if (!address.isSiteLocalAddress) { diagnostics = "Only private IPv4 addresses are supported"; return }
        val iface = runCatching { candidates().singleOrNull() }.getOrNull()
        if (iface == null || !HotspotDiscovery.hosts(iface.address.address, iface.networkPrefixLength.toInt()).any { it.contentEquals(address.address) }) { diagnostics = "FTP target must be a peer on the detected hotspot subnet"; return }
        checking = true
        val token = generation
        Thread {
            val result = runCatching { Socket().use { it.bind(InetSocketAddress(iface.address, 0)); it.connect(InetSocketAddress(address, port), 1500); it.soTimeout = 1500; val banner = ByteArray(3); java.io.DataInputStream(it.getInputStream()).readFully(banner); if (String(banner, Charsets.US_ASCII) == "220") "FTP service found at $ip:$port; device identity not verified" else "Port reachable, FTP banner not confirmed" } }.getOrElse { "FTP not confirmed at $ip:$port" }
            ticker.post { if (token == generation && !destroyed) { diagnostics = result; checking = false } }
        }.start()
    }

    fun startHotspot(restoreOnly: Boolean = false) {
        if (ui.state == HotspotState.STARTING || ui.state == HotspotState.ACTIVE) return
        ticker.removeCallbacks(retry)
        before = try { HotspotDiscovery.interfaces().map { HotspotDiscovery.key(it) }.toSet() } catch (e: Exception) { ui = HotspotUi(HotspotState.ERROR, message = "Cannot inspect network interfaces"); return }
        val token = ++generation
        ui = HotspotUi(HotspotState.STARTING, message = "Starting local-only hotspot")
        try {
            if (direct) {
                val band = WifiDirectBand.fromPreference(getSharedPreferences("hotspot", MODE_PRIVATE).getString(WifiDirectBand.PREF_KEY, null))
                startDirect(token, band, restoreOnly)
                return
            }
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(value: WifiManager.LocalOnlyHotspotReservation) {
                    if (token != generation || destroyed) { value.close(); return }
                    reservation = value
                    val credentials = if (Build.VERSION.SDK_INT >= 30) {
                        val config = value.softApConfiguration
                        Pair(config.ssid.orEmpty(), config.passphrase.orEmpty())
                    } else {
                        @Suppress("DEPRECATION")
                        val config = value.wifiConfiguration
                        Pair(config?.SSID.orEmpty(), config?.preSharedKey.orEmpty())
                    }
                    ui = HotspotUi(HotspotState.ACTIVE, credentials.first, credentials.second, "Local-only hotspot active; Switch 2 connection not verified")
                    retryDetection(token, 5)
                    beginHealth()
                }
                override fun onStopped() {
                    if (token != generation) return
                    recover("Hotspot stopped by Android; attempting one recovery")
                }
                override fun onFailed(reason: Int) {
                    if (token != generation) return
                    recover("Hotspot unavailable (Android error $reason)")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            ui = HotspotUi(HotspotState.ERROR, message = "Required Wi-Fi permission unavailable")
        } catch (e: RuntimeException) {
            ui = HotspotUi(HotspotState.ERROR, message = "Unable to start hotspot: ${e.javaClass.simpleName}")
        }
    }
    fun stopHotspot() {
        generation++
        ticker.removeCallbacks(health)
        groupCheckPending = false
        ticker.removeCallbacks(retry)
        stopProxy()
        stopHttp()
        stopDns()
        directInterface = null
        detectedEndpoint = null
        hotspotIp = ""
        checking = false
        diagnostics = "Not checked"
        if (ownsGroup) { channel?.let { runCatching { p2p?.removeGroup(it, null) } }; ownsGroup = false }
        channel?.close()
        channel = null
        p2p = null
        reservation?.close()
        reservation = null
        ui = HotspotUi()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("hotspot", MODE_PRIVATE)
        val restoreOnly = intent?.action == RESTORE_DIRECT
        if (intent?.action == "STOP") {
            prefs.edit().remove(DIRECT_GROUP_OWNED).apply()
            stopHotspot()
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("hotspot", "Offline hotspot", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, HotspotService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startForeground(1, Notification.Builder(this, "hotspot").setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("SwitchNest offline hotspot").setContentText("Local-only hotspot session; open app for status").setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, "Stop", stop).build()).build())
        instance = this
        if (ui.state == HotspotState.ACTIVE || ui.state == HotspotState.STARTING) return START_NOT_STICKY
        retries = 0
        httpWanted = true
        direct = prefs.getBoolean("direct", true)
        if (restoreOnly && (!direct || !prefs.getBoolean(DIRECT_GROUP_OWNED, false))) {
            stopSelf()
        } else {
            startHotspot(restoreOnly)
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        destroyed = true
        stopHotspot()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
