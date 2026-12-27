package monster.hexe.schlummerfunk.monitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import monster.hexe.schlummerfunk.connection.LanAddress
import monster.hexe.schlummerfunk.protocol.Crypto

/** Reports changes of the network, and finds the Wi-Fi even if Android prefers mobile data. */
class Networks(private val context: Context, private val scope: CoroutineScope, private val onChange: () -> Unit) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var pending: Job? = null
    private var known = ""
    @Volatile private var wifi: Network? = null
    @Volatile private var default: Network? = null
    private var forced = false

    private inner class Callback(private val isWifi: Boolean) : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isWifi) { wifi = network; bind() } else default = network
            changed()
        }

        override fun onLost(network: Network) {
            if (isWifi) { if (wifi == network) { wifi = null; bind() } } else if (default == network) default = null
            changed()
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = changed()
    }

    private val defaultCallback = Callback(false)
    private val wifiCallback = Callback(true)

    /** Without any network nothing can be heard, whatever the other phone does. */
    val online: Boolean get() = wifi != null || default != null || LanAddress.own().isNotEmpty() // or this phone is the hotspot

    fun start(forceWifi: Boolean) {
        forced = forceWifi
        manager.registerDefaultNetworkCallback(defaultCallback)
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        // A request, unlike a callback, also keeps a Wi-Fi without internet connected.
        if (forceWifi) manager.requestNetwork(request, wifiCallback) else manager.registerNetworkCallback(request, wifiCallback)
        known = "" // the first callbacks only tell what is there already
    }

    fun stop() {
        pending?.cancel()
        for (c in listOf(defaultCallback, wifiCallback)) try { manager.unregisterNetworkCallback(c) } catch (_: IllegalArgumentException) { }
        if (forced) manager.bindProcessToNetwork(null)
        wifi = null
        default = null
    }

    private fun bind() {
        if (forced) manager.bindProcessToNetwork(wifi)
    }

    private fun signature() = "$default|$wifi|" + LanAddress.own().joinToString()

    /** Several callbacks arrive for one change. */
    private fun changed() {
        scope.launch {
            pending?.cancel()
            pending = scope.launch {
                delay(700)
                val now = signature()
                val old = known
                known = now
                if (now == old || old.isEmpty()) return@launch
                Diag.log("network changed: wifi=${wifi != null} default=${default != null}")
                onChange()
            }
        }
    }

    /** For connections to the other phone in the same network. */
    fun openLanSocket(address: InetSocketAddress): Socket {
        wifi?.let { network ->
            val s = network.socketFactory.createSocket()
            try {
                s.connect(address, 3000)
                return s
            } catch (_: IOException) {
                s.close()
            }
        }
        // No Wi-Fi: this phone may be the hotspot itself.
        val s = Socket()
        try {
            s.connect(address, 3000)
            return s
        } catch (e: IOException) {
            s.close()
            throw e
        }
    }

    /** Own address and router address in the Wi-Fi. */
    fun router(): Pair<Inet4Address, Inet4Address>? {
        val p = manager.getLinkProperties(wifi ?: return null) ?: return null
        val own = p.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return null
        val gateway = p.routes.firstNotNullOfOrNull { r -> (r.gateway as? Inet4Address)?.takeIf { r.isDefaultRoute && !it.isAnyLocalAddress } } ?: return null
        return own to gateway
    }
}

/** DNS-SD with a random name, so that nobody in the network can see who announces what. */
class Discovery(context: Context, private val scope: CoroutineScope) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val multicast = context.applicationContext.getSystemService(WifiManager::class.java)
        .createMulticastLock("schlummerfunk:discovery").apply { setReferenceCounted(false) }
    /** Many phones ignore questions from the network while their screen is off, unless somebody holds this. */
    private val answering = context.applicationContext.getSystemService(WifiManager::class.java)
        .createMulticastLock("schlummerfunk:announce").apply { setReferenceCounted(false) }
    private var announcedAt = 0L
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val found = HashMap<String, InetSocketAddress>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    /** While a phone is [missing], this one must be easy to find. Android sends an announcement only once, so it is repeated. */
    fun beFound(port: Int, missing: Boolean) {
        if (!missing) { if (answering.isHeld) answering.release() } else {
            if (!answering.isHeld) answering.acquire()
            if (SystemClock.elapsedRealtime() - announcedAt > AGAIN_MS) announce(port)
        }
    }

    fun announce(port: Int) {
        unregister()
        announcedAt = SystemClock.elapsedRealtime()
        val info = NsdServiceInfo().apply { serviceName = Crypto.randomId(); serviceType = TYPE; this.port = port }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo?) {}
            override fun onRegistrationFailed(info: NsdServiceInfo?, error: Int) = Diag.log("announce failed: $error")
            override fun onServiceUnregistered(info: NsdServiceInfo?) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo?, error: Int) {}
        }
        registration = l
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) } catch (e: RuntimeException) { registration = null; Diag.log("announce: $e") }
    }

    fun stopAnnouncing() {
        unregister()
        if (answering.isHeld) answering.release()
    }

    private fun unregister() {
        registration?.let { try { nsd.unregisterService(it) } catch (_: IllegalArgumentException) { } }
        registration = null
    }

    fun search(onFound: (Set<InetSocketAddress>) -> Unit) {
        if (discovery != null) return
        multicast.acquire()
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                scope.launch { queue += info; resolve(onFound) }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                scope.launch { if (found.remove(info.serviceName) != null) onFound(found.values.toSet()) }
            }

            override fun onStartDiscoveryFailed(type: String?, error: Int) {
                Diag.log("search failed: $error")
                scope.launch { discovery = null }
            }

            override fun onDiscoveryStarted(type: String?) {}
            override fun onDiscoveryStopped(type: String?) {}
            override fun onStopDiscoveryFailed(type: String?, error: Int) {}
        }
        discovery = l
        try { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l) } catch (e: RuntimeException) { discovery = null; Diag.log("search: $e") }
    }

    @Suppress("DEPRECATION") // the replacement needs Android 14
    private fun resolve(onFound: (Set<InetSocketAddress>) -> Unit) {
        if (resolving) return // Android can only resolve one at a time
        val next = queue.removeFirstOrNull() ?: return
        resolving = true
        try {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) = done(info)
                override fun onResolveFailed(info: NsdServiceInfo?, error: Int) = done(null)
                private fun done(info: NsdServiceInfo?) {
                    scope.launch {
                        resolving = false
                        if (discovery != null) info?.host?.let {
                            found[info.serviceName] = InetSocketAddress(it, info.port)
                            onFound(found.values.toSet())
                        }
                        resolve(onFound)
                    }
                }
            })
        } catch (_: RuntimeException) {
            resolving = false
        }
    }

    fun stopSearching() {
        discovery?.let { try { nsd.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) { } }
        discovery = null
        resolving = false // if Android has forgotten to answer
        queue.clear()
        found.clear()
        if (multicast.isHeld) multicast.release()
    }

    private companion object {
        const val TYPE = "_sfk1._tcp"
        const val AGAIN_MS = 5 * 60_000L
    }
}
