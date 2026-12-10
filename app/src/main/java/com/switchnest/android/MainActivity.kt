package com.switchnest.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.net.InetAddress
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object Foundation {
    val modules = listOf("Offline Hotspot", "FTP Manager", "Homebrew Manager")
    const val connectionStatus = "Not connected"
}
enum class HotspotState { OFF, STARTING, ACTIVE, ERROR }
data class HotspotUi(val state: HotspotState = HotspotState.OFF, val ssid: String = "", val password: String = "", val message: String = "Hotspot stopped", val frequencyMhz: Int? = null)

class MainActivity : ComponentActivity() {
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val required = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        val granted = grants[required] == true
        if (granted && !isDestroyed) startHotspot()
        else if (!isDestroyed) error = "Wi-Fi permission denied"
    }
    private fun hotspotPermission() = if (Build.VERSION.SDK_INT >= 33)
        Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    private fun requestHotspot() {
        val required = hotspotPermission()
        if (checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED) startHotspot()
        else permission.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(required) else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, required))
    }
    private var error by mutableStateOf("")
    private fun startHotspot(action: String? = null) {
        error = ""
        try { startForegroundService(Intent(this, HotspotService::class.java).setAction(action)) }
        catch (e: RuntimeException) { error = "Unable to start service: ${e.javaClass.simpleName}" }
    }
    private fun stopHotspot() {
        startService(Intent(this, HotspotService::class.java).setAction("STOP"))
    }
    override fun onStart() {
        super.onStart()
        if (HotspotService.instance != null || checkSelfPermission(hotspotPermission()) != PackageManager.PERMISSION_GRANTED) return
        if (getSharedPreferences("connection_mode", MODE_PRIVATE).getBoolean("pc_hotspot", false)) return
        val prefs = getSharedPreferences("hotspot", MODE_PRIVATE)
        if (prefs.getBoolean("direct", true) && prefs.getBoolean(HotspotService.DIRECT_GROUP_OWNED, false)) {
            startHotspot(HotspotService.RESTORE_DIRECT)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NetworkRoutes.initialize(this)
        setContent {
            val service = HotspotService.instance
            val appearance = remember { getSharedPreferences("appearance", Context.MODE_PRIVATE) }
            var themeMode by remember { mutableStateOf(runCatching { NestThemeMode.valueOf(appearance.getString("theme", "DARK").orEmpty()) }.getOrDefault(NestThemeMode.DARK)) }
            SwitchNestTheme(themeMode) {
                Dashboard(service?.ui ?: if (error.isEmpty()) HotspotUi() else HotspotUi(HotspotState.ERROR, message = error), ::requestHotspot, ::stopHotspot, service?.diagnostics ?: "Not checked", service?.checking ?: false, { service?.checkNetwork() }, { ip, port -> service?.checkFtp(ip, port) }, service?.dnsStatus ?: "DNS stopped", { service?.startDns(it) }, { service?.stopDns() }, service?.detectedEndpoint, service?.hotspotIp.orEmpty(), { service?.discoverSwitch() }, { service?.detectHotspotIp() }, service?.httpStatus ?: "Local HTTP test stopped", { service?.resumeHttp() }, { service?.pauseHttp() }, themeMode, { mode -> themeMode = mode; appearance.edit().putString("theme",mode.name).apply() })
            }
        }
    }
}
@Composable
fun Dashboard(hotspot: HotspotUi, start: () -> Unit, stop: () -> Unit, diagnostics: String, checking: Boolean, checkNetwork: () -> Unit, checkFtp: (String, Int) -> Unit, dnsStatus: String, startDns: (String) -> Unit, stopDns: () -> Unit, detectedEndpoint: Pair<String, Int>?, hotspotIp: String, discover: () -> Unit, detectHotspot: () -> Unit, httpStatus: String, startHttp: () -> Unit, stopHttp: () -> Unit, themeMode: NestThemeMode, changeTheme: (NestThemeMode) -> Unit) {
    var discoveryRequested by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val endpointPrefs = remember { context.getSharedPreferences("last_ftp", Context.MODE_PRIVATE) }
    var history by remember {
        mutableStateOf(FtpAddressHistory.decode(endpointPrefs.getString("history", "").orEmpty()))
    }
    // Older versions also saved banner-only checks, so use that address as a hint until verified.
    val legacyEndpoint = remember { FtpAddressHistory.decode(endpointPrefs.getString("endpoint", "").orEmpty()).firstOrNull() }
    val lastEndpoint = history.firstOrNull() ?: legacyEndpoint
    var addressInput by rememberSaveable { mutableStateOf("") }
    var portInput by rememberSaveable { mutableStateOf("1337") }
    fun fillAddress(host: String, number: Int) {
        addressInput = host
        portInput = number.toString()
    }
    fun rememberConnection(host: String, number: Int) {
        val updated = FtpAddressHistory.record(history, host, number)
        if (updated != history) {
            endpointPrefs.edit().putString("history", FtpAddressHistory.encode(updated)).apply()
            history = updated
        }
    }
    val modePrefs=remember { context.getSharedPreferences("connection_mode",0) }
    var external by remember { mutableStateOf(modePrefs.getBoolean("pc_hotspot",false)) }
    var modeSettings by rememberSaveable { mutableStateOf(false) }
    var wifiLink by remember { mutableStateOf<Pair<Network, LinkAddress>?>(null) }
    var externalChecking by remember { mutableStateOf(false) }
    var externalMessage by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val cm = remember { context.getSystemService(ConnectivityManager::class.java) }
    DisposableEffect(cm) {
        val links = mutableMapOf<Network, LinkAddress>()
        fun selectWifi() {
            val network = cm.activeNetwork?.takeIf(links::containsKey) ?: links.keys.firstOrNull()
            wifiLink = network?.let { it to links.getValue(it) }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val link = properties.linkAddresses.firstOrNull { FtpBrowser.isLocalIpv4(it.address) }
                if (link == null) links.remove(network) else links[network] = link
                selectWifi()
            }
            override fun onLost(network: Network) {
                links.remove(network)
                selectWifi()
            }
        }
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback,
            Handler(Looper.getMainLooper()),
        )
        onDispose { cm.unregisterNetworkCallback(callback) }
    }
    val useWifi = hotspot.state == HotspotState.OFF || hotspot.state == HotspotState.ERROR
    val wifiRoute = if (useWifi) wifiLink else null
    val externalIp = wifiRoute?.second?.address?.hostAddress.orEmpty()
    val ftpSource = if (useWifi) externalIp else if (!external && hotspot.state == HotspotState.ACTIVE) hotspotIp else ""
    val ftpActive = ftpSource.isNotBlank()
    var ip by remember(ftpSource, wifiRoute, external) { mutableStateOf("") }
    var port by remember(ftpSource, wifiRoute, external) { mutableStateOf("1337") }
    var reconnect by remember(ftpSource, wifiRoute, external) { mutableIntStateOf(0) }
    fun connectTo(host: String, number: Int) {
        fillAddress(host, number)
        ip = host
        port = number.toString()
        reconnect++
    }
    val latestUseWifi by rememberUpdatedState(useWifi)
    var ftpConnected by remember(ftpSource, wifiRoute, ip, port, ftpActive) { mutableStateOf(false) }
    fun findFtp() {
        if (!ftpActive) return
        if (!useWifi) { discoveryRequested = true; discover(); return }
        if (externalChecking) return
        val route = wifiRoute ?: return
        val source = route.second.address
        externalChecking = true
        externalMessage = "Searching Wi-Fi subnet…"
        val current = addressInput to (portInput.toIntOrNull() ?: 1337)
        val cached = lastEndpoint
        scope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching {
                check(NetworkRoutes.wifi(source) == route.first) { "Wi-Fi network changed" }
                val iface = HotspotDiscovery.interfaces().map { it.second }.firstOrNull {
                    it.address == source && it.networkPrefixLength.toInt() == route.second.prefixLength
                } ?: error("Automatic discovery is unavailable on this Wi-Fi network. Enter the FTP address manually.")
                val hosts = HotspotDiscovery.hosts(source.address, route.second.prefixLength)
                    .map { InetAddress.getByAddress(it).hostAddress }.toSet()
                fun verify(address: String, number: Int): Boolean = address in hosts && number in 1..65535 && runCatching {
                    FtpBrowser.list(source, InetAddress.getByName(address), number, "/")
                }.isSuccess
                val preferred = listOfNotNull(current, cached).distinct().firstOrNull { verify(it.first, it.second) }
                if (preferred != null) listOf(preferred) else HotspotDiscovery.findEndpoints(iface) { true }
                    .filter { verify(it.first, it.second) }
            } }
            if (latestUseWifi && wifiLink == route) {
                val found = result.getOrDefault(emptyList())
                if (found.size == 1) {
                    val (address, number) = found.single()
                    connectTo(address, number)
                    rememberConnection(address, number)
                    externalMessage = "FTP login verified via Wi-Fi"
                } else externalMessage = result.exceptionOrNull()?.message
                    ?: if (found.isEmpty()) "No FTP server found" else "Multiple FTP servers found; enter IP manually"
            }
            externalChecking = false
        }
    }
    val center=remember { TransferCenterState(context.applicationContext) }
    var showTransferHistory by remember { mutableStateOf(false) }
    val notificationPermission=androidx.activity.compose.rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    if(showTransferHistory) AlertDialog(onDismissRequest={showTransferHistory=false},title={Text("FTP transfer history")},text={
        Column(Modifier.heightIn(max=400.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(center.history.isEmpty()) Text("No recorded transfers")
            center.history.forEach { Text(it,style=MaterialTheme.typography.bodySmall);HorizontalDivider() }
        }
    },confirmButton={TextButton(onClick={showTransferHistory=false}) { Text("Close") }},dismissButton={TextButton(enabled=!center.running,onClick={center.clear()}) { Text("Clear history") }})
    LaunchedEffect(wifiRoute) { externalMessage = "" }
    LaunchedEffect(checking, detectedEndpoint, discoveryRequested) {
        if (discoveryRequested && !checking) {
            detectedEndpoint?.takeIf { !useWifi && ftpActive }?.let { (host, number) ->
                connectTo(host, number)
            }
            discoveryRequested = false
        }
    }
    LaunchedEffect(hotspot.state) { if (hotspot.state == HotspotState.ACTIVE) detectHotspot() }
    val prefs = context.getSharedPreferences("hotspot", Context.MODE_PRIVATE)
    var direct by remember { mutableStateOf(prefs.getBoolean("direct", true)) }
    var ssid by remember { mutableStateOf(prefs.getString("ssid", "DIRECT-SN-SwitchNest").orEmpty()) }
    var password by remember { mutableStateOf(prefs.getString("password", "").orEmpty()) }
    var directBand by remember { mutableStateOf(WifiDirectBand.fromPreference(prefs.getString(WifiDirectBand.PREF_KEY, null))) }
    fun saveHotspotSettings() {
        prefs.edit().putBoolean("direct", direct).putString("ssid", ssid).putString("password", password)
            .putString(WifiDirectBand.PREF_KEY, directBand.name).apply()
    }
    val editable = hotspot.state == HotspotState.OFF || hotspot.state == HotspotState.ERROR
    val valid = !direct || (ssid.matches(Regex("DIRECT-[A-Za-z0-9]{2}-.+")) && ssid.toByteArray().size <= 32 && password.length in 8..63 && password.all { it.code in 32..126 })
    var tab by rememberSaveable { mutableStateOf(0) }
    val tabs = listOf("Home","FTP","Homebrew","Settings")
    var showCredentials by remember(hotspot.state) { mutableStateOf(false) }
    var guide by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var setup by rememberSaveable { mutableStateOf(false) }
    var hotspotSettings by rememberSaveable { mutableStateOf(false) }
    var appearanceSettings by rememberSaveable { mutableStateOf(false) }
    var helpSettings by rememberSaveable { mutableStateOf(false) }
    var aboutSettings by rememberSaveable { mutableStateOf(false) }
    var resetSettings by rememberSaveable { mutableStateOf(false) }
    if(resetSettings) AlertDialog(onDismissRequest={resetSettings=false},title={Text("Reset settings?")},text={Text("Restore the default hotspot mode, Wi-Fi band, Wi-Fi name and theme. The hotspot password will need to be configured again. Saved files, homebrew and FTP bookmarks will not be removed.")},confirmButton={TextButton(enabled=editable,onClick={
        prefs.edit().remove("direct").remove("ssid").remove("password").remove(WifiDirectBand.PREF_KEY).remove(HotspotService.DIRECT_GROUP_OWNED).apply()
        direct=true;directBand=WifiDirectBand.TWO_GHZ;ssid="DIRECT-SN-SwitchNest";password="";ip="";port="1337";fillAddress("",1337);changeTheme(NestThemeMode.DARK);resetSettings=false
    }) { Text("Reset") }},dismissButton={TextButton(onClick={resetSettings=false}) { Text("Cancel") }})
    if(setup) AlertDialog(onDismissRequest={setup=false},title={Text("Set up your hotspot")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Choose a Wi-Fi name and password. Keep Wi-Fi enabled.")
            OutlinedTextField(value=ssid,onValueChange={ssid=it},label={Text("Wi-Fi name (DIRECT-SN-…)")},singleLine=true)
            OutlinedTextField(value=password,onValueChange={password=it},label={Text("Password (8–63 characters)")},singleLine=true,visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation())
            Text("Verify internet isolation before connecting your console.")
        }
    },confirmButton={TextButton(enabled=valid && editable,onClick={saveHotspotSettings();setup=false;start()}) { Text("Save and start") }},dismissButton={TextButton(onClick={setup=false}) { Text("Cancel") }})

    val haptics=androidx.compose.ui.platform.LocalHapticFeedback.current
    Scaffold(bottomBar = {
        NavigationBar {
            tabs.forEachIndexed { index, label ->
                NavigationBarItem(selected = tab == index,onClick = { if(tab!=index) haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); tab = index },icon = { NestNavIcon(index) },label = { Text(label, maxLines = 1,style=MaterialTheme.typography.labelMedium) },colors=NavigationBarItemDefaults.colors(indicatorColor=MaterialTheme.colorScheme.primaryContainer,selectedIconColor=MaterialTheme.colorScheme.primary,selectedTextColor=MaterialTheme.colorScheme.primary))
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if(tab==0 || tab==3) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                NestPageTitle(if(tab==0) "SwitchNest" else "Settings")
                if(tab==0) Text("Android Edition", style = MaterialTheme.typography.titleMedium)
            }
            androidx.compose.animation.AnimatedVisibility(visible=center.running) { Card(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp)) {
                Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(center.label,style=MaterialTheme.typography.titleSmall)
                    LinearProgressIndicator(progress={center.done.toFloat()/center.total.coerceAtLeast(1)},modifier=Modifier.fillMaxWidth())
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("${center.done} / ${center.total} processed",modifier=Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                        TextButton(onClick={tab=1;center.open()}) { Text("View transfer") }
                    }
                }
            }
            }
            Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.TopCenter) {
                RetainedPage(tab == 0) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=16.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(external) Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("External SwitchNest Hotspot",style=MaterialTheme.typography.titleMedium)
                Text(if(ftpActive) "Wi-Fi address: $externalIp" else "Connect to your PC SwitchNest Wi-Fi first.")
                Text("Verify the PC hotspot blocks console internet access. Keep mobile data enabled for homebrew downloads.")
                if (ftpConnected) Text("FTP connected via Wi-Fi")
            } }
            if(!external) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    NestStatusIcon(hotspot.state==HotspotState.ACTIVE,hotspot.state==HotspotState.ERROR)
                    Text("Offline Hotspot",style=MaterialTheme.typography.titleMedium)
                    Text(when(hotspot.state) { HotspotState.ACTIVE -> "Hotspot active"; HotspotState.STARTING -> "Starting hotspot…"; HotspotState.ERROR -> "Unable to start hotspot"; HotspotState.OFF -> "Hotspot stopped" },style=MaterialTheme.typography.headlineSmall,color=if(hotspot.state==HotspotState.ACTIVE) MaterialTheme.colorScheme.primary else if(hotspot.state==HotspotState.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    if(hotspot.state==HotspotState.ACTIVE) {
                        Text(hotspot.ssid)
                        OutlinedButton(onClick={showCredentials=!showCredentials},modifier=Modifier.fillMaxWidth()) { Text(if(showCredentials) "Hide Wi-Fi details" else "Show Wi-Fi details") }
                        if(showCredentials) WifiCredentials(hotspot.ssid,hotspot.password)
                    }
                    hotspot.frequencyMhz?.let { Text("Wi-Fi Direct frequency: $it MHz", style = MaterialTheme.typography.bodySmall) }
                    if(hotspot.state==HotspotState.ERROR) Text(hotspot.message, style = MaterialTheme.typography.bodySmall)
                    if(hotspot.state==HotspotState.STARTING) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Button(modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),onClick={
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                        if(!editable) stop() else if(!valid) setup=true else { saveHotspotSettings();start() }
                    }) { Text(if(editable) "Start Hotspot" else "Stop Hotspot") }
                    if(hotspot.state==HotspotState.ERROR) TextButton(onClick={tab=3;advanced=true}) { Text("Troubleshoot connection") }
                    Text("Verify internet isolation before connecting your console.",style=MaterialTheme.typography.bodySmall)
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Nintendo Switch 2",style=MaterialTheme.typography.titleLarge)
                    val canEdit = !checking && !externalChecking && !center.running
                    FtpAddressFields(addressInput, portInput, { addressInput = it }, { portInput = it },
                        history, ::fillAddress, canEdit)
                    FtpServerReminder()
                    Button(onClick={findFtp()},enabled=ftpActive && canEdit,modifier=Modifier.fillMaxWidth()) { Text(if(checking || externalChecking) "Checking…" else "Find My Switch IP") }
                    val inputPort = portInput.toIntOrNull()
                    val addressValid = FtpBrowser.localAddress(addressInput.trim()) != null
                    if (useWifi && !external) {
                        Text(if (ftpActive) "FTP available over Wi-Fi" else "Connect to Wi-Fi or start the hotspot", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(enabled=ftpActive && canEdit && addressValid && inputPort != null && inputPort in 1..65535,onClick={
                        inputPort?.let { connectTo(addressInput.trim(), it) }
                    }) { Text("Check FTP connection") }
                    if (ftpConnected && addressInput.trim() == ip && inputPort == port.toIntOrNull()) {
                        Text("Connected to FTP server successfully", color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.bodyMedium)
                    } else if (addressInput.isNotBlank()) {
                        Text("FTP connection not verified", color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                    }
                    if (useWifi && externalMessage.isNotBlank()) Text(externalMessage, style = MaterialTheme.typography.bodySmall)
                    if (!useWifi && !checking && (diagnostics.startsWith("FTP candidates:") || diagnostics.startsWith("No FTP server found"))) {
                        Text(diagnostics, style = MaterialTheme.typography.bodySmall)
                    }
                    if (ftpActive && addressValid && inputPort != null && inputPort in 1..65535) {
                        val selected = addressInput.trim() == ip && inputPort == port.toIntOrNull()
                        OutlinedButton(enabled = selected || canEdit, onClick = {
                            if (!selected) connectTo(addressInput.trim(), inputPort)
                            tab = 1
                        }, modifier = Modifier.fillMaxWidth()) { Text("Open FTP Manager") }
                    }
                }
            }
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    TextButton(onClick={guide=!guide},modifier=Modifier.fillMaxWidth()) { Text(if(guide) "Hide connection guide" else "Connection guide") }
                    Text("IMPORTANT! READ FIRST!",modifier=Modifier.fillMaxWidth(),textAlign=androidx.compose.ui.text.style.TextAlign.Center,color=Color(0xFFF5C66D),fontWeight=androidx.compose.ui.text.font.FontWeight.Bold,style=MaterialTheme.typography.labelMedium)
                    if(guide) {
                        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text("1. Start SwitchNest Hotspot",style=MaterialTheme.typography.titleMedium)
                            Text("Start the offline hotspot and verify that a test device cannot access the internet.")
                            HorizontalDivider()
                            Text("2. Connect your Switch 2",style=MaterialTheme.typography.titleMedium)
                            Text("Open System Settings → Internet → Internet Settings. Select your SwitchNest Wi-Fi network and enter its password.")
                            Text("The first connection test may fail. Continue until you see Change Settings (network settings).",color=MaterialTheme.colorScheme.tertiary)
                            HorizontalDivider()
                            Text("3. Configure network settings",style=MaterialTheme.typography.titleMedium)
                            Text("Select Change Settings and enter these values:")
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                    listOf("IP address" to "Automatic","DNS" to "Automatic","Proxy settings" to "On","Server" to hotspotIp.ifEmpty { "Start hotspot first" },"Port" to FilteredProxy.PORT.toString(),"Authentication" to "Off").forEach { (label,value) ->
                                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                            Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                                            Text(value,color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                    TextButton(enabled=hotspotIp.isNotEmpty(),modifier=Modifier.fillMaxWidth(),onClick={context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Proxy IP",hotspotIp))}) { Text("Copy proxy IP") }
                                }
                            }
                            Text("Save your settings and reconnect.")
                            HorizontalDivider()
                            Text("4. Start FTP server",style=MaterialTheme.typography.titleMedium)
                            Text("Launch the FTP server on your Switch 2, then tap Find My Switch IP or enter the address manually.")
                            HorizontalDivider()
                            Text("5. Ready to use",style=MaterialTheme.typography.titleMedium)
                            Text("After verifying FTP connectivity, open FTP Manager to transfer files or Homebrew to install apps.")
                        }
                    }
                }
            }
                    }
                }
                RetainedPage(tab == 1) {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        val testedHost = ip
                        val testedPort = port.toIntOrNull() ?: 0
                        key(ftpSource, wifiRoute, testedHost, testedPort, ftpActive) {
                            FtpBrowserPanel(ftpSource, testedHost, testedPort, ftpActive, ::connectTo, {findFtp()},
                                checking || externalChecking, center, { connected ->
                                    ftpConnected = connected
                                    if (connected) rememberConnection(testedHost, testedPort)
                                }, reconnect, history)
                        }
                    }
                }
                RetainedPage(tab == 2) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        HomebrewManagerPanel(ftpSource, ip, port.toIntOrNull() ?: 0, ftpActive && ftpConnected)
                    }
                }
                RetainedPage(tab == 3) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Preferences",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            SettingsSection("Appearance","Theme and display",appearanceSettings,{appearanceSettings=!appearanceSettings}) {
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    NestThemeMode.values().forEach { mode ->
                        FilterChip(selected=themeMode==mode,onClick={changeTheme(mode)},label={Text(mode.name.lowercase().replaceFirstChar { it.uppercase() })})
                    }
                }
            }
            SettingsSection("Hotspot configuration",if(direct) "Wi-Fi Direct • ${directBand.label}" else "AndroidShare",hotspotSettings,{hotspotSettings=!hotspotSettings}) {
                if(editable) {
                    Row(verticalAlignment=Alignment.CenterVertically) { RadioButton(selected=direct,onClick={direct=true});Text("Wi-Fi Direct (preferred)") }
                    Row(verticalAlignment=Alignment.CenterVertically) { RadioButton(selected=!direct,onClick={direct=false});Text("AndroidShare (fallback)") }
                    if(direct) {
                        Text("Wi-Fi band", style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WifiDirectBand.entries.forEach { band ->
                                FilterChip(selected = directBand == band, onClick = { directBand = band }, label = { Text(band.label) })
                            }
                        }
                        OutlinedTextField(value=ssid,onValueChange={ssid=it},label={Text("Wi-Fi name")},singleLine=true,modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(value=password,onValueChange={password=it},label={Text("Password (8–63 ASCII characters)")},singleLine=true,modifier=Modifier.fillMaxWidth(),visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation())
                        if(!valid) Text("Use DIRECT-XX-… for the name and a valid password.",style=MaterialTheme.typography.bodySmall)
                    }
                    Button(enabled=valid,onClick={saveHotspotSettings();hotspotSettings=false}) { Text("Save hotspot settings") }
                } else Text("Stop the hotspot to change its configuration.")
            }
            Text("Connection and support",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            SettingsSection("Advanced Settings",if(external) "PC Hotspot" else "Android Hotspot",modeSettings,{modeSettings=!modeSettings}) {
                Text("Connection mode",style=MaterialTheme.typography.titleSmall)
                val canChange=hotspot.state==HotspotState.OFF && !center.running && !externalChecking && !checking
                Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(selected=!external,enabled=canChange,onClick={external=false;modePrefs.edit().putBoolean("pc_hotspot",false).apply()})
                    Column { Text("Android Hotspot");Text("Default · Use your phone as an offline hotspot.",style=MaterialTheme.typography.bodySmall) }
                }
                Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(selected=external,enabled=canChange,onClick={external=true;modePrefs.edit().putBoolean("pc_hotspot",true).apply()})
                    Column { Text("PC Hotspot");Text("Connect through SwitchNest AIO on your PC.",style=MaterialTheme.typography.bodySmall) }
                }
                if(!canChange) Text("Stop the hotspot and finish active transfers or discovery before changing mode.",style=MaterialTheme.typography.bodySmall)
            }
            FilteredProxySettings(direct, hotspot.state, hotspotIp)
            SettingsSection("Advanced diagnostics","Manual FTP and network tools",advanced,{advanced=!advanced}) {
                Text(hotspot.message)
                Text("Gateway: "+hotspotIp.ifEmpty { "Not detected" })
                if(hotspot.state==HotspotState.ACTIVE) {
                    OutlinedButton(onClick=checkNetwork,enabled=!checking) { Text("DNS / network diagnostics") }
                    Text("FTP discovery checks ports 1337 and 5000.")
                    OutlinedTextField(value=addressInput,onValueChange={addressInput=it},label={Text("Switch 2 IPv4 address")},singleLine=true,modifier=Modifier.fillMaxWidth())
                    OutlinedTextField(value=portInput,onValueChange={portInput=it},label={Text("FTP port")},singleLine=true,modifier=Modifier.fillMaxWidth())
                    OutlinedButton(onClick={checkFtp(addressInput,portInput.toIntOrNull() ?: 0)},enabled=!checking && addressInput.isNotBlank() && (portInput.toIntOrNull() ?: 0) in 1..65535) { Text("Check Switch FTP") }
                    Text(diagnostics)
                    OutlinedButton(onClick=detectHotspot) { Text("Detect hotspot IPv4") }
                    OutlinedButton(onClick=startHttp) { Text("Restart compatibility responder") }
                    Text(httpStatus)
                } else Text("Start the hotspot to run network diagnostics.")
            }
            SettingsSection("Troubleshooting","Connection help and common issues",helpSettings,{helpSettings=!helpSettings}) {
                Text("Keep Wi-Fi enabled. If Wi-Fi Direct fails, stop the hotspot and try AndroidShare.")
                Text("Verify internet isolation using a test client before connecting your console.")
                Text("If FTP discovery fails, check that the Switch 2 FTP server is running and both devices are on the same Wi-Fi subnet. You can enter the address manually for a routed local network.")
                TextButton(onClick={guide=true;tab=0}) { Text("Open connection guide") }
            }
            Text("Transfers",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            OutlinedButton(onClick={showTransferHistory=true},modifier=Modifier.fillMaxWidth()) { Text("FTP transfer history") }
            if(Build.VERSION.SDK_INT>=33) OutlinedButton(onClick={notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)},modifier=Modifier.fillMaxWidth()) { Text("Allow transfer notifications") }
            Text("Transfers continue while navigating tabs. Closing or recreating the app may interrupt them.",style=MaterialTheme.typography.bodySmall)
            Text("Application",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            SettingsSection("About SwitchNest","Version "+BuildConfig.VERSION_NAME,aboutSettings,{aboutSettings=!aboutSettings}) {
                Text("SwitchNest Android",style=MaterialTheme.typography.titleLarge)
                Text("Offline hotspot, FTP Manager and Homebrew Manager for Nintendo Switch 2.")
                Text("Version: "+BuildConfig.VERSION_NAME)
                Text("Build: "+BuildConfig.GIT_COMMIT,style=MaterialTheme.typography.bodySmall)
                Text("FTP is unencrypted. Internet isolation must be verified on your device.",style=MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(enabled=editable,onClick={resetSettings=true},modifier=Modifier.fillMaxWidth()) { Text("Reset preferences") }
            if(!editable) Text("Stop the hotspot before resetting preferences.",style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun FilteredProxySettings(direct: Boolean, hotspotState: HotspotState, hotspotIp: String) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("filtered_proxy", Context.MODE_PRIVATE) }
    var rules by rememberSaveable { mutableStateOf(prefs.getString("allowlist", ProxyAllowlist.defaultRules).orEmpty()) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val service = HotspotService.instance
    val running = service?.proxyActive == true
    SettingsSection("Filtered internet", if (running) "On" else "Off", expanded, { expanded = !expanded }) {
        Text("Use port ${FilteredProxy.PORT} in the Switch’s proxy settings. Turning on filtered internet allows HTTPS connections to entries on the allowlist.")
        if (hotspotIp.isNotBlank()) Text("Proxy address ${hotspotIp}:${FilteredProxy.PORT}")
        OutlinedTextField(
            value = rules,
            onValueChange = { if (it.length <= 8192) rules = it },
            label = { Text("Allowlist") },
            supportingText = { Text("One hostname, IP address, or CIDR range per line. *.example.com allows subdomains.") },
            minLines = 3,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
            enabled = !running,
        )
        if (running) {
            OutlinedButton(onClick = { service?.stopProxy() }) { Text("Turn filtered internet off") }
        } else {
            OutlinedButton(
                enabled = direct && hotspotState == HotspotState.ACTIVE && service != null,
                onClick = { service?.startProxy(rules) },
            ) { Text("Turn filtered internet on") }
            if (!direct || hotspotState != HotspotState.ACTIVE) Text("Start the SwitchNest Wi-Fi Direct hotspot first.")
        }
        Text(service?.proxyStatus ?: "Filtered internet is off")
        ProxyDebugSettings(HotspotService.proxyDebugLog)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProxyDebugSettings(log: ProxyDebugLog) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(log.enabled) }
    var view by remember { mutableStateOf(log.view()) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    var saveStatus by remember { mutableStateOf("") }
    LaunchedEffect(log) {
        log.updates.collectLatest {
            while (true) {
                view = log.view()
                delay(view.expiresIn ?: break)
            }
        }
    }
    val saveLog = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) scope.launch {
            saveStatus = withContext(Dispatchers.IO) {
                runCatching {
                    val contents = log.export()
                    checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(contents)
                    }
                }.fold({ "Proxy log saved" }, { "Could not save the proxy log" })
            }
        }
    }

    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Debug connection log", Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = {
            log.enable(it)
            enabled = it
        }, modifier = Modifier.semantics { contentDescription = "Debug connection log" })
    }
    if (enabled || view.hasFile) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showLog = true }) { Text("Show log") }
            OutlinedButton(enabled = view.hasFile, onClick = { saveLog.launch("switchnest-proxy-log.txt") }) { Text("Save log") }
        }
        Text("The text file includes both retained 10-minute log segments.", style = MaterialTheme.typography.bodySmall)
    }
    if (showLog) {
        AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("Live connection log") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Hits in the last 10 minutes", style = MaterialTheme.typography.titleSmall)
                    if (view.hits.isEmpty()) Text("No proxy attempts in the last 10 minutes")
                    else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(view.hits.entries.sortedWith(compareByDescending<Map.Entry<String, ProxyDebugLog.Hits>> { it.value.attempts }.thenBy { it.key }), key = { it.key }) { (target, hits) ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(target, style = MaterialTheme.typography.bodyMedium)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("${hits.attempts} attempts", style = MaterialTheme.typography.labelMedium)
                                    HitLabel("Pass ${hits.passed}", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                                    HitLabel("Block ${hits.blocked}", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                                    if (hits.errors > 0) Text("Error ${hits.errors}", style = MaterialTheme.typography.labelMedium)
                                    if (hits.local > 0) Text("Local ${hits.local}", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    if (view.omitted > 0) Text("Log limit reached. ${view.omitted} attempts omitted.")
                }
            },
            confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } },
        )
    }
    if (saveStatus.isNotBlank()) Text(saveStatus, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun HitLabel(label: String, background: Color, foreground: Color) {
    Surface(color = background, contentColor = foreground, shape = MaterialTheme.shapes.extraSmall) {
        Text(label, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FtpAddressFields(
    host: String, port: String, onHostChange: (String) -> Unit, onPortChange: (String) -> Unit,
    history: List<Pair<String, Int>>, onSelect: (String, Int) -> Unit, enabled: Boolean
) {
    var expanded by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ExposedDropdownMenuBox(
            expanded = expanded && enabled && history.isNotEmpty(),
            onExpandedChange = { expanded = it && enabled && history.isNotEmpty() },
            modifier = Modifier.weight(2f)
        ) {
            OutlinedTextField(
                value = host, onValueChange = { expanded = false; onHostChange(it) },
                label = { Text("Switch IP") }, singleLine = true, enabled = enabled,
                modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryEditable, enabled)
            )
            ExposedDropdownMenu(expanded = expanded && enabled && history.isNotEmpty(), onDismissRequest = { expanded = false }) {
                history.forEach { (address, number) ->
                    DropdownMenuItem(text = { Text("$address:$number") }, onClick = {
                        expanded = false
                        onSelect(address, number)
                    })
                }
            }
        }
        OutlinedTextField(
            value = port, onValueChange = onPortChange, label = { Text("Port") },
            singleLine = true, enabled = enabled, modifier = Modifier.weight(1f)
        )
    }
}

// Hidden managers stay composed so navigation preserves active transfer scopes.
@Composable
private fun RetainedPage(visible: Boolean, content: @Composable () -> Unit) {
    Layout(content = content, modifier = if (visible) Modifier.widthIn(max=1000.dp).fillMaxSize() else Modifier.size(0.dp)) { measurables, constraints ->
        if (visible) {
            val children = measurables.map { it.measure(constraints) }
            layout(constraints.maxWidth,constraints.maxHeight) { children.forEach { it.placeRelative(0,0) } }
        } else {
            layout(0,0) {}
        }
    }
}

@Composable
fun WifiCredentials(ssid: String, password: String) {
    val context = LocalContext.current
    var show by remember(ssid, password) { mutableStateOf(false) }
    var expanded by remember(ssid, password) { mutableStateOf(false) }
    val qr = remember(ssid, password) { runCatching { WifiQr.bitmap(ssid, password).asImageBitmap() }.getOrNull() }
    fun copy(label: String, value: String) {
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
    }
    Text("SSID: $ssid")
    OutlinedButton(onClick = { copy("SSID", ssid) }) { Text("Copy SSID") }
    Text("Password: " + if (show) password else "••••••••")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") }
        OutlinedButton(onClick = { copy("Wi-Fi password", password) }) { Text("Copy password") }
    }
    if (qr != null) {
        Image(qr, contentDescription = "Wi-Fi connection QR code", modifier = Modifier.size(200.dp))
        OutlinedButton(onClick = { expanded = true }) { Text("Enlarge QR code") }
        Text("Scan with your phone camera to connect.")
        if (expanded) AlertDialog(onDismissRequest = { expanded = false }, title = { Text("Scan to connect") }, text = { Image(qr, contentDescription = "Wi-Fi QR code", modifier = Modifier.fillMaxWidth().aspectRatio(1f)) }, confirmButton = { TextButton(onClick = { expanded = false }) { Text("Close") } })
    } else Text("QR code unavailable")
}

@Composable
private fun SettingsSection(title:String,subtitle:String,expanded:Boolean,toggle:()->Unit,content:@Composable ColumnScope.()->Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton(onClick=toggle,modifier=Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title,style=MaterialTheme.typography.titleMedium)
                        Text(subtitle,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    NestChevron(expanded)
                }
            }
            if(expanded) { HorizontalDivider();content() }
        }
    }
}
