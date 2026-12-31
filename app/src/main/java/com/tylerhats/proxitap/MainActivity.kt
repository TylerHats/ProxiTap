package com.tylerhats.proxitap

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.navDeepLink
import com.tylerhats.proxitap.audio.AudioRoute
import com.tylerhats.proxitap.audio.CallService
import com.tylerhats.proxitap.audio.PeerQuality
import com.tylerhats.proxitap.audio.RawParticipant
import com.tylerhats.proxitap.network.LocalNetworkManager
import com.tylerhats.proxitap.ui.screens.*
import com.tylerhats.proxitap.ui.theme.ProxiTapTheme
import com.tylerhats.proxitap.util.SecurityUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ProxiTapTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ProxiTapApp()
                }
            }
        }
    }
}

@Composable
fun ProxiTapApp() {
    val context = LocalContext.current
    val navController = rememberNavController()
    var isHost by rememberSaveable { mutableStateOf(false) }
    var hostQrPayload by remember { mutableStateOf<String?>(null) }

    val permissionsToRequest = remember {
        buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    LaunchedEffect(Unit) {
        val ungrantedPermissions = permissionsToRequest.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (ungrantedPermissions.isNotEmpty()) {
            permissionLauncher.launch(ungrantedPermissions.toTypedArray())
        }
    }

    val mediaProjectionManager = remember(context) {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }
    var pendingLobbyAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var captureIntentData by remember { mutableStateOf<Intent?>(null) }
    var captureIntentResult by remember { mutableStateOf(0) }

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            captureIntentData = result.data
            captureIntentResult = result.resultCode
            pendingLobbyAction?.invoke()
        } else {
            Toast.makeText(context, "Permission required for Media Lobby", Toast.LENGTH_LONG).show()
        }
        pendingLobbyAction = null
    }

    var callService by remember { mutableStateOf<CallService?>(null) }

    fun getNetworkManager(mode: String?): LocalNetworkManager? {
        val s = callService ?: return null
        return if (mode == "hotspot") s.hotspotImpl else s.nanImpl
    }

    DisposableEffect(context) {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service as CallService.LocalBinder
                callService = binder.getService()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                callService = null
            }
        }
        val intent = Intent(context, CallService::class.java)
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        onDispose {
            try { context.unbindService(connection) } catch (_: Exception) {}
        }
    }

    val discoveredLobbies = remember { mutableStateListOf<DiscoveredLobby>() }
    val lobbyLastSeen = remember { mutableStateMapOf<String, Long>() }

    // Reusable fallback flows to avoid allocating new StateFlows during Compose recompositions
    val defaultFalseFlow = remember { MutableStateFlow(false) }
    val defaultTrueFlow = remember { MutableStateFlow(true) }
    val defaultEmptyListFlow = remember { MutableStateFlow<List<String>>(emptyList()) }
    val defaultRawListFlow = remember { MutableStateFlow<List<RawParticipant>>(emptyList()) }
    val defaultQualityMapFlow = remember { MutableStateFlow<Map<String, PeerQuality>>(emptyMap()) }
    val defaultStatsMapFlow = remember { MutableStateFlow<Map<String, String>>(emptyMap()) }
    val defaultRouteFlow = remember { MutableStateFlow(AudioRoute.EARPIECE) }

    NavHost(navController = navController, startDestination = "home") {
        composable("home") {
            HomeScreen(
                onHostClick = { name, pin, useHotspot, isMediaLobby, isBidirectional, requiresProjection ->
                    isHost = true
                    val safeName = Uri.encode(SecurityUtils.sanitizeLobbyName(name))
                    val safePin = Uri.encode(if (pin.isNullOrBlank()) "NONE" else pin)
                    val startAction = {
                        navController.navigate(
                            "lobby?name=$safeName&pin=$safePin&hotspot=$useHotspot&media=$isMediaLobby&bidi=$isBidirectional&reqProj=$requiresProjection"
                        )
                    }
                    if (requiresProjection) {
                        pendingLobbyAction = startAction
                        screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
                    } else {
                        startAction()
                    }
                },
                onJoinClick = {
                    isHost = false
                    navController.navigate("scanner")
                },
                onSearchAreaClick = {
                    isHost = false
                    navController.navigate("serverList")
                }
            )
        }

        composable("serverList") {
            LaunchedEffect(callService) {
                val svc = callService ?: return@LaunchedEffect
                discoveredLobbies.clear()
                lobbyLastSeen.clear()
                svc.nanImpl.discoverLobbies { name, isProtected, isMedia, isBidi, fullPayload ->
                    val parts = fullPayload.split("|")
                    val sessionKey = parts.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: fullPayload
                    lobbyLastSeen[sessionKey] = System.currentTimeMillis()
                    val item = DiscoveredLobby(name, isProtected, isMedia, isBidi, fullPayload)
                    val existingIndex = discoveredLobbies.indexOfFirst {
                        (it.payload.split("|").getOrNull(2)?.takeIf { sid -> sid.isNotEmpty() } ?: it.payload) == sessionKey
                    }
                    if (existingIndex != -1) {
                        discoveredLobbies[existingIndex] = item
                    } else {
                        discoveredLobbies.add(item)
                    }
                }
                while (true) {
                    delay(4000L)
                    val cutoff = System.currentTimeMillis() - 12_000L
                    discoveredLobbies.removeAll { lobby ->
                        val key = lobby.payload.split("|").getOrNull(2)?.takeIf { it.isNotEmpty() } ?: lobby.payload
                        (lobbyLastSeen[key] ?: 0L) < cutoff
                    }
                }
            }
            DisposableEffect(callService) {
                onDispose {
                    callService?.nanImpl?.stopDiscovery()
                }
            }
            ServerListScreen(
                discoveredLobbies = discoveredLobbies,
                onLobbyClick = { lobby, pinInput ->
                    callService?.nanImpl?.stopDiscovery()
                    val encodedService = Uri.encode(lobby.payload)
                    val safePin = Uri.encode(if (pinInput.isBlank()) "NONE" else pinInput)
                    val parts = lobby.payload.split("|")
                    val groupVoiceEnabled = if (parts.size >= 6) parts[5] == "1" else false
                    navController.navigate(
                        "call?mode=nan&service=$encodedService&media=${lobby.isMedia}&bidi=${lobby.isBidi}&pin=$safePin&groupVoice=$groupVoiceEnabled&protected=${lobby.isProtected}"
                    )
                },
                onBackClick = {
                    callService?.nanImpl?.stopDiscovery()
                    navController.popBackStack()
                }
            )
        }

        composable(
            route = "lobby?name={name}&pin={pin}&hotspot={hotspot}&media={media}&bidi={bidi}&reqProj={reqProj}",
            arguments = listOf(
                navArgument("name") { defaultValue = "ProxiTap_Lobby" },
                navArgument("pin") { defaultValue = "" },
                navArgument("hotspot") { defaultValue = "false" },
                navArgument("media") { defaultValue = "false" },
                navArgument("bidi") { defaultValue = "false" },
                navArgument("reqProj") { defaultValue = "false" }
            )
        ) { backStackEntry ->
            val name = backStackEntry.arguments?.getString("name") ?: "ProxiTap_Lobby"
            val pinArg = backStackEntry.arguments?.getString("pin") ?: ""
            val pin = if (pinArg == "NONE") "" else pinArg
            val useHotspot = backStackEntry.arguments?.getString("hotspot") == "true"
            val isMediaLobby = backStackEntry.arguments?.getString("media") == "true"
            val isBidirectional = backStackEntry.arguments?.getString("bidi") == "true"
            val requiresProjection = backStackEntry.arguments?.getString("reqProj") == "true"
            val isGroupVoice = isMediaLobby && !requiresProjection
            val modeStr = if (useHotspot) "hotspot" else "nan"
            val activeManager = getNetworkManager(modeStr)

            BackHandler {
                hostQrPayload = null
                captureIntentData = null
                captureIntentResult = 0
                callService?.endCall()
                navController.popBackStack()
            }

            var servicePayload by remember { mutableStateOf<String?>(null) }
            var hostNetworkReady by remember { mutableStateOf(false) }

            LaunchedEffect(name, pin, activeManager) {
                if (activeManager != null && !hostNetworkReady) {
                    try {
                        servicePayload = activeManager.startHosting(name, pin, isMediaLobby, isBidirectional, isGroupVoice)
                        hostNetworkReady = true
                    } catch (e: Exception) {
                        Log.e("MainActivity", "Failed to start hosting", e)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                "Unable to start lobby: ${e.message ?: "Network unavailable"}",
                                Toast.LENGTH_LONG
                            ).show()
                            captureIntentData = null
                            captureIntentResult = 0
                            callService?.endCall()
                            navController.popBackStack()
                        }
                    }
                }
            }

            val hasJoined by (callService?.hasJoined ?: defaultFalseFlow).collectAsState()

            LaunchedEffect(hostNetworkReady, callService, hasJoined) {
                val svc = callService
                if (hostNetworkReady && svc != null && !hasJoined) {
                    val intent = Intent(context, CallService::class.java).apply {
                        putExtra("start_epoch", svc.allocateStartEpoch())
                        putExtra("isMediaLobby", isMediaLobby)
                        putExtra("isBidirectional", isBidirectional)
                        putExtra("isGroupVoice", isGroupVoice)
                        putExtra("requiresProjection", requiresProjection)
                        if (isMediaLobby && requiresProjection && captureIntentData != null) {
                            putExtra("media_projection_data", captureIntentData)
                            putExtra("media_projection_result", captureIntentResult)
                        }
                    }
                    // Consume single-use MediaProjection grant immediately after handing to CallService
                    captureIntentData = null
                    captureIntentResult = 0

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                    svc.setHasJoined(true)
                    val sid = if (modeStr == "nan") svc.nanImpl.currentSessionId else ""
                    svc.startHostSignaling(mode = modeStr, pin = pin, sessionId = sid)
                }
            }

            val finalPayload = remember(servicePayload, pin) {
                servicePayload?.let { payload ->
                    val cleanPayload = payload.removePrefix("PROXI:NAN:S:").removePrefix("WIFI:T:WPA;S:")
                    val encodedPayload = Uri.encode(cleanPayload)
                    "https://pt.htsth.app/join?mode=$modeStr&service=$encodedPayload&media=$isMediaLobby&bidi=$isBidirectional&groupVoice=$isGroupVoice&protected=${pin.isNotBlank()}"
                }
            }

            var qrBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }

            LaunchedEffect(finalPayload) {
                if (finalPayload != null) {
                    hostQrPayload = finalPayload
                    withContext(Dispatchers.IO) {
                        qrBitmap = generateQrCode(finalPayload, 300)
                    }
                } else {
                    qrBitmap = null
                }
            }

            if (finalPayload != null && qrBitmap != null) {
                LobbyScreen(
                    qrPayload = finalPayload,
                    qrBitmap = qrBitmap,
                    onStartCallClick = {
                        navController.navigate("call?mode=$modeStr&media=$isMediaLobby&bidi=$isBidirectional&groupVoice=$isGroupVoice")
                    }
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
        }

        composable("scanner") {
            ScannerScreen(
                onQrCodeScanned = { url ->
                    try {
                        val uri = Uri.parse(url)
                        navController.navigate(uri)
                    } catch (e: Exception) {
                        Log.e("MainActivity", "Failed to parse QR URL", e)
                    }
                },
                onCancelClick = { navController.popBackStack() }
            )
        }

        composable("qr?payload={payload}") { backStackEntry ->
            val payload = backStackEntry.arguments?.getString("payload")
            LobbyScreen(
                qrPayload = payload ?: "",
                buttonText = "Return to Call",
                onStartCallClick = { navController.popBackStack() }
            )
        }

        composable(
            route = "call?mode={mode}&service={service}&pin={pin}&media={media}&bidi={bidi}&groupVoice={groupVoice}&protected={protected}",
            arguments = listOf(
                navArgument("mode") { type = NavType.StringType; defaultValue = "nan" },
                navArgument("service") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("pin") { type = NavType.StringType; defaultValue = "" },
                navArgument("media") { type = NavType.StringType; defaultValue = "false" },
                navArgument("bidi") { type = NavType.StringType; defaultValue = "false" },
                navArgument("groupVoice") { type = NavType.StringType; defaultValue = "false" },
                navArgument("protected") { type = NavType.StringType; defaultValue = "false" }
            ),
            deepLinks = listOf(
                navDeepLink {
                    uriPattern = "https://pt.htsth.app/join?mode={mode}&service={service}&pin={pin}&media={media}&bidi={bidi}&groupVoice={groupVoice}&protected={protected}"
                },
                navDeepLink {
                    uriPattern = "https://pt.htsth.app/join?mode={mode}&service={service}&media={media}&bidi={bidi}&groupVoice={groupVoice}&protected={protected}"
                },
                navDeepLink {
                    uriPattern = "https://pt.htsth.app/join?mode={mode}&service={service}&media={media}&bidi={bidi}&groupVoice={groupVoice}"
                }
            )
        ) { backStackEntry ->
            val service = backStackEntry.arguments?.getString("service")
            val mode = backStackEntry.arguments?.getString("mode") ?: "nan"
            val isMediaLobby = backStackEntry.arguments?.getString("media") == "true"
            val isBidirectional = backStackEntry.arguments?.getString("bidi") == "true"
            val isGroupVoice = backStackEntry.arguments?.getString("groupVoice") == "true"
            val protectedArg = backStackEntry.arguments?.getString("protected") == "true"
            val pinArg = backStackEntry.arguments?.getString("pin") ?: ""
            val initialPin = if (pinArg == "NONE") "" else pinArg
            val activeManager = getNetworkManager(mode)

            val isDeepLinkJoin = service != null
            if (isDeepLinkJoin) isHost = false

            val nanIsProtected = mode == "nan" && service?.split("|")?.getOrNull(1) == "1"
            val isLobbyProtected = protectedArg || nanIsProtected

            var enteredPin by rememberSaveable(service) { mutableStateOf(initialPin) }
            var showPinPrompt by rememberSaveable(service) {
                mutableStateOf(isDeepLinkJoin && isLobbyProtected && initialPin.isBlank())
            }
            var pinInputField by remember { mutableStateOf("") }

            var isJoiningLobby by rememberSaveable(service) { mutableStateOf(isDeepLinkJoin) }
            val hasJoined by (callService?.hasJoined ?: defaultFalseFlow).collectAsState()
            val isConnecting by (callService?.isConnecting ?: defaultTrueFlow).collectAsState()
            val isReconnecting by (callService?.isReconnecting ?: defaultFalseFlow).collectAsState()

            var showPeerMediaProjectionPrompt by remember(service) {
                mutableStateOf(isDeepLinkJoin && isMediaLobby && isBidirectional && !isGroupVoice && captureIntentData == null)
            }

            LaunchedEffect(service, activeManager, hasJoined, showPinPrompt, showPeerMediaProjectionPrompt) {
                if (service != null && activeManager != null && !hasJoined && !showPinPrompt && !showPeerMediaProjectionPrompt) {
                    try {
                        val prefix = if (mode == "hotspot") "WIFI:T:WPA;S:" else "PROXI:NAN:S:"
                        val payload = "$prefix$service"
                        val joined = activeManager.joinLobby(payload, enteredPin)

                        if (joined) {
                            val requiresProj = isMediaLobby && isBidirectional && !isGroupVoice && captureIntentData != null
                            val intent = Intent(context, CallService::class.java).apply {
                                callService?.let { putExtra("start_epoch", it.allocateStartEpoch()) }
                                putExtra("isMediaLobby", isMediaLobby)
                                putExtra("isBidirectional", isBidirectional)
                                putExtra("isGroupVoice", isGroupVoice)
                                putExtra("requiresProjection", requiresProj)
                                if (requiresProj && captureIntentData != null) {
                                    putExtra("media_projection_data", captureIntentData)
                                    putExtra("media_projection_result", captureIntentResult)
                                }
                            }
                            captureIntentData = null
                            captureIntentResult = 0

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                context.startForegroundService(intent)
                            } else {
                                context.startService(intent)
                            }
                            isJoiningLobby = false
                        } else {
                            captureIntentData = null
                            captureIntentResult = 0
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to connect. Incorrect PIN or Host unavailable.", Toast.LENGTH_LONG).show()
                                callService?.endCall()
                                navController.navigate("home") {
                                    popUpTo("home") { inclusive = true }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("MainActivity", "Failed to join lobby", e)
                        captureIntentData = null
                        captureIntentResult = 0
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "Error connecting to lobby.", Toast.LENGTH_LONG).show()
                            callService?.endCall()
                            navController.navigate("home") {
                                popUpTo("home") { inclusive = true }
                            }
                        }
                    }
                }
            }

            LaunchedEffect(isJoiningLobby, callService, hasJoined) {
                val svc = callService
                if (!isJoiningLobby && !isHost && svc != null && !hasJoined) {
                    val hostIp = getNetworkManager(mode)?.getLocalIpAddress()
                    if (hostIp != null) {
                        svc.setHasJoined(true)
                        val formattedIp = if (hostIp.contains(":")) "[$hostIp]" else hostIp
                        val guestSid = if (mode == "nan" && service != null) {
                            service.split("|").getOrNull(2) ?: ""
                        } else {
                            ""
                        }
                        svc.startPeerSignaling(
                            mode = mode,
                            hostIp = formattedIp,
                            pin = enteredPin,
                            sessionId = guestSid
                        )
                    }
                }
            }

            DisposableEffect(context) {
                val activity = context as? Activity
                if (activity != null) {
                    val isVoiceStream = !isMediaLobby || isGroupVoice
                    activity.volumeControlStream = if (isVoiceStream) {
                        AudioManager.STREAM_VOICE_CALL
                    } else {
                        AudioManager.STREAM_MUSIC
                    }
                }

                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        if (intent?.action == "com.tylerhats.proxitap.CALL_ENDED") {
                            hostQrPayload = null
                            captureIntentData = null
                            captureIntentResult = 0
                            navController.navigate("home") {
                                popUpTo("home") { inclusive = true }
                            }
                        }
                    }
                }
                val filter = IntentFilter("com.tylerhats.proxitap.CALL_ENDED")
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                onDispose {
                    try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
                    activity?.volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
                }
            }

            val isSpeaking by (callService?.isSpeaking ?: defaultFalseFlow).collectAsState()
            val isMuted by (callService?.isMuted ?: defaultFalseFlow).collectAsState()
            val audioRoute by (callService?.audioRoute ?: defaultRouteFlow).collectAsState()
            val participants by (callService?.participants ?: defaultEmptyListFlow).collectAsState()
            val stats by (callService?.connectionStats ?: defaultStatsMapFlow).collectAsState()
            val peerQualities by (callService?.peerQualities ?: defaultQualityMapFlow).collectAsState()
            val rawParticipants by (callService?.rawParticipants ?: defaultRawListFlow).collectAsState()
            val isActualHost by (callService?.isHostSignalingFlow ?: defaultFalseFlow).collectAsState()
            val effectiveHost = isActualHost || isHost

            when {
                showPinPrompt -> {
                    BackHandler {
                        captureIntentData = null
                        captureIntentResult = 0
                        callService?.endCall()
                        navController.navigate("home") {
                            popUpTo("home") { inclusive = true }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Protected Lobby", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                "This lobby requires a PIN to join.",
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(24.dp))
                            OutlinedTextField(
                                value = pinInputField,
                                onValueChange = { pinInputField = it },
                                label = { Text("Enter Lobby PIN") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(24.dp))
                            Button(
                                onClick = {
                                    enteredPin = pinInputField
                                    showPinPrompt = false
                                },
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Join Lobby")
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            OutlinedButton(
                                onClick = {
                                    navController.navigate("home") {
                                        popUpTo("home") { inclusive = true }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                }
                showPeerMediaProjectionPrompt -> {
                    BackHandler {
                        captureIntentData = null
                        captureIntentResult = 0
                        callService?.endCall()
                        navController.navigate("home") {
                            popUpTo("home") { inclusive = true }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Bidirectional Media Sharing", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                "This lobby is configured for Bidirectional Media Sharing, meaning you will share your device's system audio while listening to others.\n\nTo join, please grant screen/audio capture permission.",
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(32.dp))
                            Button(
                                onClick = {
                                    pendingLobbyAction = {
                                        showPeerMediaProjectionPrompt = false
                                    }
                                    screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
                                },
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Grant Permission & Join")
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                            OutlinedButton(
                                onClick = {
                                    navController.navigate("home") {
                                        popUpTo("home") { inclusive = true }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                }
                else -> {
                    CallScreen(
                        isHost = effectiveHost,
                        isMuted = isMuted,
                        isSpeaking = isSpeaking,
                        isConnecting = isConnecting || isJoiningLobby,
                        isReconnecting = isReconnecting,
                        isMediaLobby = isMediaLobby,
                        isGroupVoice = callService?.isGroupVoice ?: isGroupVoice,
                        isBidirectional = callService?.isBidirectional ?: isBidirectional,
                        audioRoute = audioRoute,
                        participants = participants,
                        rawParticipants = rawParticipants,
                        peerQualities = peerQualities,
                        stats = stats,
                        onAudioRouteToggle = { callService?.cycleAudioRoute() },
                        onMuteToggle = { callService?.toggleMute() },
                        onEndCallClick = {
                            hostQrPayload = null
                            captureIntentData = null
                            captureIntentResult = 0
                            callService?.endCall()
                            navController.navigate("home") {
                                popUpTo("home") { inclusive = true }
                            }
                        },
                        onSettingsClick = {
                            navController.navigate(
                                "settings?media=$isMediaLobby&host=$effectiveHost&group=${callService?.isGroupVoice ?: false}&bidi=$isBidirectional"
                            )
                        },
                        onWebPlayerClick = {
                            context.startActivity(Intent(context, WebBrowserActivity::class.java))
                        },
                        onShowQrCodeClick = {
                            hostQrPayload?.let { payload ->
                                navController.navigate("qr?payload=${Uri.encode(payload)}")
                            }
                        }
                    )
                }
            }
        }

        composable(
            route = "settings?media={media}&host={host}&group={group}&bidi={bidi}",
            arguments = listOf(
                navArgument("media") { defaultValue = "false" },
                navArgument("host") { defaultValue = "true" },
                navArgument("group") { defaultValue = "false" },
                navArgument("bidi") { defaultValue = "false" }
            )
        ) { backStackEntry ->
            val isMediaRoute = backStackEntry.arguments?.getString("media") == "true"
            val isHostRoute = backStackEntry.arguments?.getString("host") == "true"
            val isGroupRoute = backStackEntry.arguments?.getString("group") == "true"
            val isBidiRoute = backStackEntry.arguments?.getString("bidi") == "true"
            SettingsScreen(
                isHost = isHostRoute,
                isMediaLobby = isMediaRoute,
                isGroupVoice = isGroupRoute,
                isBidirectional = isBidiRoute,
                onBackClick = { navController.popBackStack() }
            )
        }
    }
}
