package com.duckchess.live.debug

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers only Android's local ADB Wireless Debugging DNS-SD ports.
 * The actual ADB connection is made over device loopback, not the advertised LAN host.
 */
internal class WirelessAdbDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val lock = Any()
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun startPairingDiscovery(onPort: (Int) -> Unit, onError: (String) -> Unit) {
        startDiscovery("_adb-tls-pairing._tcp.", true, onPort, onError)
    }

    fun startConnectDiscovery(onPort: (Int) -> Unit, onError: (String) -> Unit) {
        startDiscovery("_adb-tls-connect._tcp.", false, onPort, onError)
    }

    @Suppress("DEPRECATION")
    private fun startDiscovery(
        serviceType: String,
        pairing: Boolean,
        onPort: (Int) -> Unit,
        onError: (String) -> Unit
    ) {
        stopDiscovery(pairing)
        acquireMulticastLock()
        val delivered = AtomicBoolean(false)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.orEmpty().contains(serviceType.removeSuffix("."))) return
                if (delivered.get()) return
                try {
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            if (!delivered.get()) onError("ADB service resolution failed ($errorCode).")
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            if (delivered.get()) return
                            val resolvedHost = info.host
                            if (resolvedHost == null || !isLocalAddress(resolvedHost)) {
                                onError("Ignored an ADB service that did not resolve to this device.")
                                return
                            }
                            if (!delivered.compareAndSet(false, true)) return
                            if (info.port !in 1..65535) {
                                onError("ADB service returned an invalid port.")
                            } else {
                                // Same-device adbd is reached through loopback. Never fall back
                                // to an unverified Wi-Fi host advertised by another network peer.
                                onPort(info.port)
                            }
                        }
                    })
                } catch (_: Throwable) {
                    onError("Unable to resolve the local ADB service.")
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(type: String) = Unit

            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                stopDiscovery(pairing)
                onError("ADB service discovery failed ($errorCode).")
            }

            override fun onStopDiscoveryFailed(type: String, errorCode: Int) {
                try { nsd.stopServiceDiscovery(this) } catch (_: Throwable) {}
                onError("ADB discovery could not stop cleanly ($errorCode).")
            }
        }
        synchronized(lock) {
            if (pairing) pairingListener = listener else connectListener = listener
        }
        try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: Throwable) {
            stopDiscovery(pairing)
            onError(error.message ?: "ADB service discovery is unavailable.")
        }
    }

    private fun isLocalAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                val addresses = network.inetAddresses
                while (addresses.hasMoreElements()) {
                    val local = addresses.nextElement()
                    if (local.address.contentEquals(address.address)) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun stopPairingDiscovery() {
        stopDiscovery(true)
    }

    fun stopConnectDiscovery() {
        stopDiscovery(false)
    }

    @Suppress("DEPRECATION")
    private fun stopDiscovery(pairing: Boolean) {
        val listener = synchronized(lock) {
            val old = if (pairing) pairingListener else connectListener
            if (pairing) pairingListener = null else connectListener = null
            old
        }
        if (listener != null) {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Throwable) {}
        }
        releaseMulticastLockIfIdle()
    }

    fun stopAll() {
        stopDiscovery(true)
        stopDiscovery(false)
    }

    private fun acquireMulticastLock() {
        synchronized(lock) {
            try {
                if (multicastLock?.isHeld == true) return
                multicastLock = wifi.createMulticastLock("duckchessplus-adb-mdns").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseMulticastLockIfIdle() {
        synchronized(lock) {
            if (pairingListener != null || connectListener != null) return
            try {
                multicastLock?.takeIf { it.isHeld }?.release()
            } catch (_: Throwable) {
            }
            multicastLock = null
        }
    }
}
