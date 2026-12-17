package com.local.lanmirror.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredHost(
    val name: String,
    val hostAddress: String,
    val port: Int
)

/**
 * Handles offline LAN service advertisement/discovery via NsdManager
 * and detects local Wi-Fi Hotspot gateway IPs without internet access.
 */
class LanDiscovery(context: Context) {

    companion object {
        private const val TAG = "LanDiscovery"
        const val SERVICE_TYPE = "_lanmirror._tcp."

        /**
         * Detects the Hotspot Host gateway IP (e.g. 192.168.43.1) when the Viewer
         * is connected to a phone's Personal Wi-Fi Hotspot.
         */
        fun getHotspotGatewayIp(context: Context): String? {
            val appContext = context.applicationContext
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val candidates = mutableListOf<Network>()
                cm.activeNetwork?.let { candidates.add(it) }
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { net ->
                    if (!candidates.contains(net)) {
                        candidates.add(net)
                    }
                }

                for (network in candidates) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue

                    val linkProps = cm.getLinkProperties(network) ?: continue
                    // Prefer default IPv4 route gateway
                    for (route in linkProps.routes) {
                        val isDefault = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            route.isDefaultRoute
                        } else {
                            route.destination.prefixLength == 0
                        }
                        val gateway = route.gateway
                        if (isDefault && gateway is Inet4Address) {
                            val addr = gateway.hostAddress
                            if (!addr.isNullOrBlank() && addr != "0.0.0.0") {
                                return addr
                            }
                        }
                    }

                    // Fallback to any IPv4 route gateway on Wi-Fi LinkProperties
                    for (route in linkProps.routes) {
                        val gateway = route.gateway
                        if (gateway is Inet4Address) {
                            val addr = gateway.hostAddress
                            if (!addr.isNullOrBlank() && addr != "0.0.0.0") {
                                return addr
                            }
                        }
                    }

                    // Fallback to DHCP server address (API 30+)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val dhcp = linkProps.dhcpServerAddress
                        if (dhcp is Inet4Address) {
                            val addr = dhcp.hostAddress
                            if (!addr.isNullOrBlank() && addr != "0.0.0.0") {
                                return addr
                            }
                        }
                    }
                }
            }

            // Legacy fallback via WifiManager.dhcpInfo
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null) {
                @Suppress("DEPRECATION")
                val dhcpInfo = wifiManager.dhcpInfo
                if (dhcpInfo != null && dhcpInfo.gateway != 0) {
                    val ip = intToIpv4(dhcpInfo.gateway)
                    if (ip != "0.0.0.0") {
                        return ip
                    }
                }
            }
            return null
        }

        /**
         * Enumerates local IPv4 addresses on this device (prioritizing Hotspot / Wi-Fi interfaces).
         */
        fun getLocalIpAddresses(): List<String> {
            val results = mutableListOf<Pair<Int, String>>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val ifaceName = iface.name.lowercase()
                    val priority = when {
                        ifaceName.startsWith("ap") || ifaceName.startsWith("softap") ||
                            ifaceName.startsWith("swlan") -> 0
                        ifaceName.startsWith("wlan") -> 1
                        ifaceName.startsWith("eth") -> 2
                        else -> 3
                    }
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val hostAddr = addr.hostAddress ?: continue
                            results.add(priority to hostAddr)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to enumerate network interfaces", e)
            }
            return results.sortedBy { it.first }.map { it.second }.distinct()
        }

        private fun intToIpv4(ip: Int): String {
            return "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
        }
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val discoveredMap = LinkedHashMap<String, DiscoveredHost>()
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val isResolving = AtomicBoolean(false)
    private var hostsCallback: ((List<DiscoveredHost>) -> Unit)? = null

    fun registerHost(
        serviceName: String,
        port: Int = Protocol.DEFAULT_PORT,
        onRegistered: (String) -> Unit = {},
        onFailed: (Int) -> Unit = {}
    ) {
        unregisterHost()
        acquireMulticastLock()

        val cleanName = serviceName.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
            .ifEmpty { "LanMirrorHost" }

        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = cleanName
            this.serviceType = SERVICE_TYPE
            this.port = port
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "NSD registered: ${info.serviceName}")
                mainHandler.post { onRegistered(info.serviceName) }
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "NSD registration failed: $errorCode")
                if (registrationListener === this) {
                    registrationListener = null
                }
                mainHandler.post { onFailed(errorCode) }
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                Log.i(TAG, "NSD unregistered: ${arg0.serviceName}")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: $errorCode")
            }
        }
        registrationListener = listener

        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "registerService threw exception", e)
            registrationListener = null
            onFailed(-1)
        }
    }

    fun unregisterHost() {
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            nsdManager.unregisterService(listener)
        } catch (e: Exception) {
            Log.w(TAG, "unregisterService failed", e)
        }
        releaseMulticastLock()
    }

    fun startDiscovery(onHostsChanged: (List<DiscoveredHost>) -> Unit) {
        stopDiscovery()
        acquireMulticastLock()
        hostsCallback = onHostsChanged

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "NSD discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType?.contains("_lanmirror._tcp") == true) {
                    resolveQueue.offer(service)
                    processNextResolve()
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                synchronized(discoveredMap) {
                    if (discoveredMap.remove(service.serviceName) != null) {
                        notifyHostsChanged()
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "NSD discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "NSD start discovery failed: $errorCode")
                if (discoveryListener === this) {
                    discoveryListener = null
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stop discovery failed: $errorCode")
            }
        }
        discoveryListener = listener

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "discoverServices threw exception", e)
            discoveryListener = null
        }
    }

    fun stopDiscovery() {
        val listener = discoveryListener
        discoveryListener = null
        hostsCallback = null
        resolveQueue.clear()
        isResolving.set(false)
        synchronized(discoveredMap) {
            discoveredMap.clear()
        }
        if (listener != null) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(TAG, "stopServiceDiscovery failed", e)
            }
        }
        releaseMulticastLock()
    }

    private fun processNextResolve() {
        if (!isResolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            isResolving.set(false)
            return
        }

        try {
            @Suppress("DEPRECATION")
            nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
                    isResolving.set(false)
                    processNextResolve()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val hostAddr = serviceInfo.host?.hostAddress
                    if (!hostAddr.isNullOrBlank()) {
                        val host = DiscoveredHost(
                            name = serviceInfo.serviceName,
                            hostAddress = hostAddr,
                            port = serviceInfo.port
                        )
                        synchronized(discoveredMap) {
                            discoveredMap[host.name] = host
                            notifyHostsChanged()
                        }
                    }
                    isResolving.set(false)
                    processNextResolve()
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "resolveService exception", e)
            isResolving.set(false)
            processNextResolve()
        }
    }

    private fun notifyHostsChanged() {
        val cb = hostsCallback ?: return
        val snapshot = synchronized(discoveredMap) { discoveredMap.values.toList() }
        mainHandler.post { cb(snapshot) }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("LanMirrorNsdLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire multicast lock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
            multicastLock = null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release multicast lock", e)
        }
    }
}
