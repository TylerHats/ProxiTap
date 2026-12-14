package com.tylerhats.proxitap.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HotspotImpl(private val context: Context) : LocalNetworkManager {

    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val toastHandler = Handler(Looper.getMainLooper())
    private val sessionGen = AtomicLong(0)

    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var peerNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var hostIpAddress: String? = null
    @Volatile
    private var activePeerNetwork: Network? = null
    @Volatile
    private var peerInetAddress: InetAddress? = null

    override var onPeerNetworkAvailable: ((network: Network, hostIp: String, peerAddr: InetAddress?) -> Unit)? = null
    override var onHostPeerNetworkAvailable: ((peerIp: String, network: Network, peerAddr: InetAddress) -> Unit)? = null
    override var onHostPeerLost: ((peerIp: String?) -> Unit)? = null

    private fun showToast(message: String) {
        toastHandler.post {
            try {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }

    override fun getActiveNetwork(): Network? = activePeerNetwork

    override fun getPeerInetAddress(): InetAddress? = peerInetAddress

    fun currentLifecycleToken(): Long = sessionGen.get()

    fun stopIfTokenMatches(token: Long) {
        if (sessionGen.get() == token) {
            stop()
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun startHosting(
        lobbyName: String,
        pin: String,
        isMediaLobby: Boolean,
        isBidirectional: Boolean,
        isGroupVoice: Boolean
    ): String = suspendCancellableCoroutine { continuation ->
        stop()
        val gen = sessionGen.incrementAndGet()
        var attempt = 0
        val maxAttempts = 3

        continuation.invokeOnCancellation {
            if (gen == sessionGen.get()) {
                stop()
            }
        }

        fun tryStartHotspot() {
            if (gen != sessionGen.get() || !continuation.isActive) return
            attempt++
            Log.d("HotspotImpl", "Starting LocalOnlyHotspot (attempt $attempt/$maxAttempts)...")
            try {
                wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
                        super.onStarted(reservation)
                        if (gen != sessionGen.get()) {
                            try { reservation?.close() } catch (_: Exception) {}
                            return
                        }
                        hotspotReservation = reservation

                        val config = reservation?.softApConfiguration
                        val ssid = config?.ssid
                        val password = config?.passphrase

                        if (ssid != null && password != null) {
                            val qrPayload = "WIFI:T:WPA;S:$ssid;P:$password;;"
                            Log.d("HotspotImpl", "Hotspot started successfully. SSID: $ssid")
                            if (continuation.isActive) {
                                continuation.resume(qrPayload)
                            }
                        } else if (attempt < maxAttempts && continuation.isActive) {
                            showToast("Hotspot credentials incomplete, retrying ($attempt/$maxAttempts)...")
                            try { reservation?.close() } catch (_: Exception) {}
                            mainHandler.postDelayed({ tryStartHotspot() }, 700L)
                        } else if (continuation.isActive) {
                            continuation.resumeWithException(Exception("Failed to retrieve Hotspot credentials"))
                        }
                    }

                    override fun onFailed(reason: Int) {
                        super.onFailed(reason)
                        if (gen != sessionGen.get()) return
                        Log.e("HotspotImpl", "Failed to start hotspot. Reason: $reason (attempt $attempt)")
                        if (attempt < maxAttempts && continuation.isActive) {
                            showToast("Hotspot busy, retrying setup ($attempt/$maxAttempts)...")
                            mainHandler.postDelayed({ tryStartHotspot() }, 800L)
                        } else if (continuation.isActive) {
                            showToast("Failed to start local Hotspot (code $reason)")
                            continuation.resumeWithException(Exception("Hotspot failed with reason: $reason"))
                        }
                    }
                }, mainHandler)
            } catch (e: SecurityException) {
                Log.e("HotspotImpl", "SecurityException starting hotspot. Missing permissions?", e)
                showToast("Missing permission to start local Hotspot")
                if (continuation.isActive) continuation.resumeWithException(e)
            } catch (e: Exception) {
                Log.e("HotspotImpl", "Exception starting hotspot", e)
                if (attempt < maxAttempts && gen == sessionGen.get() && continuation.isActive) {
                    showToast("Hotspot error, retrying ($attempt/$maxAttempts)...")
                    mainHandler.postDelayed({ tryStartHotspot() }, 800L)
                } else if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }
        }

        tryStartHotspot()
    }

    override fun discoverLobbies(onLobbyFound: (String, Boolean, Boolean, Boolean, String) -> Unit) {
        // Hotspot discovery uses QR code
    }

    override fun stop() {
        Log.d("HotspotImpl", "Stopping Hotspot/Network...")
        sessionGen.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)

        try { hotspotReservation?.close() } catch (_: Exception) {}
        hotspotReservation = null

        peerNetworkCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        peerNetworkCallback = null
        try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
        hostIpAddress = null
        activePeerNetwork = null
        peerInetAddress = null
    }

    private fun extractHostIpv4(linkProperties: LinkProperties): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            linkProperties.dhcpServerAddress?.hostAddress?.let { return it }
        }
        for (route in linkProperties.routes) {
            if (route.isDefaultRoute && route.gateway != null) {
                return route.gateway?.hostAddress
            }
        }
        for (route in linkProperties.routes) {
            val gw = route.gateway
            if (gw is Inet4Address && !gw.isAnyLocalAddress) {
                return gw.hostAddress
            }
        }
        // Fallback: infer local-only hotspot AP address (<subnet>.1) from client IPv4 address
        for (linkAddr in linkProperties.linkAddresses) {
            val addr = linkAddr.address
            if (addr is Inet4Address) {
                val bytes = addr.address
                if (bytes.size == 4) {
                    bytes[3] = 1
                    return InetAddress.getByAddress(bytes).hostAddress
                }
            }
        }
        return null
    }

    override suspend fun joinLobby(payload: String, pin: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            stop()
            if (!payload.startsWith("WIFI:")) {
                continuation.resumeWithException(Exception("Invalid QR Code payload for Hotspot"))
                return@suspendCancellableCoroutine
            }

            val parts = payload.split(";")
            var ssid = ""
            var password = ""

            for (part in parts) {
                if (part.startsWith("S:")) ssid = part.substring(2)
                if (part.startsWith("P:")) password = part.substring(2)
            }

            if (ssid.isEmpty()) {
                continuation.resumeWithException(Exception("SSID not found in QR code"))
                return@suspendCancellableCoroutine
            }

            val gen = sessionGen.incrementAndGet()
            var attempt = 0
            val maxInitialAttempts = 2
            var joinSucceeded = false

            continuation.invokeOnCancellation {
                if (gen == sessionGen.get()) {
                    stop()
                }
            }

            fun attemptJoin() {
                if (gen != sessionGen.get() || (!continuation.isActive && !joinSucceeded)) return
                attempt++
                Log.d("HotspotImpl", "Attempting to join Hotspot SSID: $ssid (attempt $attempt)")

                peerNetworkCallback?.let {
                    try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
                }
                peerNetworkCallback = null

                val specifier = WifiNetworkSpecifier.Builder()
                    .setSsid(ssid)
                    .setWpa2Passphrase(password)
                    .build()

                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()

                val callback = object : ConnectivityManager.NetworkCallback() {
                    var isAvailable = false
                    var hasIp = false
                    var handled = false
                    var activeNet: Network? = null

                    private fun checkAndResume() {
                        if (gen != sessionGen.get()) return
                        val net = activeNet
                        val ip = hostIpAddress
                        if (isAvailable && hasIp && net != null && ip != null && !handled) {
                            handled = true
                            joinSucceeded = true
                            activePeerNetwork = net
                            val addr = try { InetAddress.getByName(ip) } catch (_: Exception) { null }
                            peerInetAddress = addr
                            onPeerNetworkAvailable?.invoke(net, ip, addr)
                            if (continuation.isActive) {
                                continuation.resume(true)
                            } else {
                                showToast("Reconnected to Host Hotspot")
                            }
                        }
                    }

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties
                    ) {
                        super.onLinkPropertiesChanged(network, linkProperties)
                        if (gen != sessionGen.get()) return
                        val discoveredIp = extractHostIpv4(linkProperties)
                        if (discoveredIp != null) {
                            hostIpAddress = discoveredIp
                            Log.d("HotspotImpl", "Host IP Discovered: $hostIpAddress")
                            hasIp = true
                            checkAndResume()
                        }
                    }

                    override fun onAvailable(network: Network) {
                        super.onAvailable(network)
                        if (gen != sessionGen.get()) {
                            try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                            return
                        }
                        Log.d("HotspotImpl", "Peer Hotspot Data Path Established!")
                        activeNet = network
                        activePeerNetwork = network
                        try { connectivityManager.bindProcessToNetwork(network) } catch (_: Exception) {}
                        isAvailable = true
                        checkAndResume()
                    }

                    override fun onLost(network: Network) {
                        super.onLost(network)
                        if (gen != sessionGen.get()) return
                        Log.w("HotspotImpl", "Hotspot Network lost")
                        activePeerNetwork = null
                        try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
                        try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                        if (peerNetworkCallback === this) peerNetworkCallback = null

                        if (!joinSucceeded) {
                            if (!handled) {
                                handled = true
                                if (attempt < maxInitialAttempts && continuation.isActive) {
                                    showToast("Hotspot link dropped during setup, retrying...")
                                    mainHandler.postDelayed({ attemptJoin() }, 700L)
                                } else if (continuation.isActive) {
                                    continuation.resume(false)
                                }
                            }
                        } else {
                            showToast("Hotspot connection lost, reconnecting...")
                            attempt = 0
                            mainHandler.postDelayed({ attemptJoin() }, 800L)
                        }
                    }

                    override fun onUnavailable() {
                        super.onUnavailable()
                        if (gen != sessionGen.get()) return
                        Log.e("HotspotImpl", "Hotspot Network unavailable (attempt $attempt)")
                        activePeerNetwork = null
                        try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
                        try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                        if (peerNetworkCallback === this) peerNetworkCallback = null

                        if (!handled) {
                            handled = true
                            if (!joinSucceeded) {
                                if (attempt < maxInitialAttempts && continuation.isActive) {
                                    showToast("Hotspot connection timed out, retrying...")
                                    mainHandler.postDelayed({ attemptJoin() }, 700L)
                                } else if (continuation.isActive) {
                                    continuation.resume(false)
                                }
                            } else {
                                mainHandler.postDelayed({ attemptJoin() }, 1200L)
                            }
                        }
                    }
                }

                peerNetworkCallback = callback
                connectivityManager.requestNetwork(request, callback, mainHandler, 15_000)
            }

            attemptJoin()
        }

    override fun getLocalIpAddress(): String? = hostIpAddress
}
