package com.tylerhats.proxitap.network

import android.net.Network
import java.net.InetAddress

interface LocalNetworkManager {
    var onPeerNetworkAvailable: ((network: Network, hostIp: String, peerAddr: InetAddress?) -> Unit)?
    var onHostPeerNetworkAvailable: ((peerIp: String, network: Network, peerAddr: InetAddress) -> Unit)?
    var onHostPeerLost: ((peerIp: String?) -> Unit)?

    suspend fun startHosting(
        lobbyName: String,
        pin: String,
        isMediaLobby: Boolean = false,
        isBidirectional: Boolean = false,
        isGroupVoice: Boolean = false
    ): String

    fun stop()
    suspend fun joinLobby(payload: String, pin: String = ""): Boolean
    fun getLocalIpAddress(): String?
    fun getActiveNetwork(): Network? = null
    fun getPeerInetAddress(): InetAddress? = null
    fun discoverLobbies(onLobbyFound: (String, Boolean, Boolean, Boolean, String) -> Unit)
}
