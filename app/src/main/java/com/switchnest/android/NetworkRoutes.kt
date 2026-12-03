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
    // No default-network fallback for the experimental proxy.
    fun isValidatedInternet(network: Network): Boolean {
        val c = manager?.getNetworkCapabilities(network) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
    }
    fun validatedInternet(): Network? {
        val cm = manager ?: return null
        val candidates = cm.allNetworks.filter(::isValidatedInternet)
        return cm.activeNetwork?.takeIf { it in candidates }
            ?: candidates.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true }
            ?: candidates.firstOrNull()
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
