package com.switchnest.android
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.InetAddress
import java.net.URL
import java.net.URLConnection

object NetworkRoutes {
    @Volatile private var manager: ConnectivityManager? = null
    fun initialize(context: Context) { manager = context.applicationContext.getSystemService(ConnectivityManager::class.java) }
    fun wifi(source: InetAddress): Network? {
        val cm = manager ?: return null
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                cm.getLinkProperties(n)?.linkAddresses?.any { it.address == source } == true
        }
    }
    internal fun isValidatedInternet(network: Network): Boolean {
        val caps = manager?.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
    }

    internal fun proxyUpstream(hotspotInterface: String): Network? {
        val cm = manager ?: return null
        val candidates = cm.allNetworks.filter { network ->
            val name = cm.getLinkProperties(network)?.interfaceName
            name != null && name != hotspotInterface && isValidatedInternet(network)
        }
        return cm.activeNetwork?.takeIf { it in candidates } ?: candidates.firstOrNull()
    }

    internal fun isProxyLan(network: Network, hotspotInterface: String): Boolean {
        val cm = manager ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        val name = cm.getLinkProperties(network)?.interfaceName ?: return false
        return name != hotspotInterface &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    internal fun proxyLan(hotspotInterface: String): Network? {
        val cm = manager ?: return null
        val networks = cm.allNetworks.filter { isProxyLan(it, hotspotInterface) }
        return cm.activeNetwork?.takeIf { it in networks } ?: networks.singleOrNull()
    }

    fun internet(url: URL): URLConnection {
        val cm = manager ?: return url.openConnection()
        val networks = cm.allNetworks.filter { n ->
            val c = cm.getNetworkCapabilities(n)
            c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        val selected = cm.activeNetwork?.takeIf { it in networks }
            ?: networks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true }
            ?: networks.firstOrNull()
        return selected?.openConnection(url) ?: url.openConnection()
    }
}
