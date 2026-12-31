package com.tylerhats.proxitap.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    isHost: Boolean = true,
    isMediaLobby: Boolean = false,
    isGroupVoice: Boolean = false,
    isBidirectional: Boolean = false,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("ProxiTapSettings", android.content.Context.MODE_PRIVATE) }
    
    var nsEnabled by remember { mutableStateOf(prefs.getBoolean("ns_enabled", true)) }
    var aecEnabled by remember { mutableStateOf(prefs.getBoolean("aec_enabled", true)) }
    var bluetoothMic by remember { mutableStateOf(prefs.getBoolean("bluetooth_mic", true)) }
    var hardwarePtt by remember { mutableStateOf(prefs.getBoolean("hardware_ptt", false)) }
    
    val bitrateOptions = remember { listOf(8000, 16000, 24000, 32000, 48000, 64000, 96000, 128000) }
    var currentBitrateIndex by remember {
        val currentBitrate = prefs.getInt("opus_bitrate", 128000).coerceIn(8000, 128000)
        val exactIdx = bitrateOptions.indexOf(currentBitrate)
        val idx = if (exactIdx != -1) {
            exactIdx
        } else {
            bitrateOptions.indexOfFirst { it >= currentBitrate }.takeIf { it != -1 } ?: (bitrateOptions.size - 1)
        }
        mutableFloatStateOf(idx.toFloat())
    }
    var dynamicBitrateEnabled by remember { mutableStateOf(prefs.getBoolean("dynamic_bitrate_enabled", true)) }
    var opusLowLatency10ms by remember { mutableStateOf(prefs.getBoolean("opus_low_latency_10ms", false)) }

    var media5msEnabled by remember { mutableStateOf(prefs.getInt("media_frame_ms", 10) == 5) }
    val mediaBitrateOptions = remember { listOf(96000, 128000, 160000, 192000, 256000) }
    var currentMediaBitrateIndex by remember {
        val currentRate = prefs.getInt("media_opus_bitrate", 160000)
        val idx = mediaBitrateOptions.indexOfFirst { it >= currentRate }.takeIf { it != -1 } ?: 2
        mutableFloatStateOf(idx.toFloat())
    }

    val groupBitrateOptions = remember { listOf(16000, 24000, 32000, 48000) }
    var currentGroupBitrateIndex by remember {
        val currentRate = prefs.getInt("group_opus_bitrate", 32000)
        val idx = groupBitrateOptions.indexOfFirst { it >= currentRate }.takeIf { it != -1 } ?: 2
        mutableFloatStateOf(idx.toFloat())
    }
    
    var maxParticipants by remember { mutableIntStateOf(prefs.getInt("max_participants", 4)) }
    var opusDtx by remember { mutableStateOf(prefs.getBoolean("opus_dtx", true)) }
    var dtxThreshold by remember { mutableFloatStateOf(prefs.getFloat("dtx_threshold", 50f)) }
    var displayName by remember { mutableStateOf(prefs.getString("display_name", android.os.Build.MODEL) ?: android.os.Build.MODEL) }

    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "ns_enabled" -> nsEnabled = prefs.getBoolean(key, true)
                "aec_enabled" -> aecEnabled = prefs.getBoolean(key, true)
                "bluetooth_mic" -> bluetoothMic = prefs.getBoolean(key, true)
                "opus_dtx" -> opusDtx = prefs.getBoolean(key, true)
                "dtx_threshold" -> dtxThreshold = prefs.getFloat(key, 50f)
                "dynamic_bitrate_enabled" -> dynamicBitrateEnabled = prefs.getBoolean(key, true)
                "opus_low_latency_10ms" -> opusLowLatency10ms = prefs.getBoolean(key, false)
                "media_frame_ms" -> media5msEnabled = prefs.getInt(key, 10) == 5
                "media_opus_bitrate" -> {
                    val rateVal = prefs.getInt(key, 160000)
                    val idx = mediaBitrateOptions.indexOf(rateVal)
                    if (idx != -1) currentMediaBitrateIndex = idx.toFloat()
                }
                "opus_bitrate" -> {
                    val bitrateVal = prefs.getInt(key, 128000)
                    val idx = bitrateOptions.indexOf(bitrateVal)
                    if (idx != -1) {
                        currentBitrateIndex = idx.toFloat()
                    }
                }
                "group_opus_bitrate" -> {
                    val rateVal = prefs.getInt(key, 32000)
                    val idx = groupBitrateOptions.indexOf(rateVal)
                    if (idx != -1) {
                        currentGroupBitrateIndex = idx.toFloat()
                    }
                }
                "max_participants" -> maxParticipants = prefs.getInt(key, 4)
                "hardware_ptt" -> hardwarePtt = prefs.getBoolean(key, false)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text("Profile & Settings", style = MaterialTheme.typography.headlineMedium)
        Spacer(modifier = Modifier.height(24.dp))
        
        OutlinedTextField(
            value = displayName,
            onValueChange = { 
                displayName = it
                prefs.edit().putString("display_name", it).apply()
            },
            label = { Text("Display Name") },
            modifier = Modifier.fillMaxWidth()
        )
        
        Spacer(modifier = Modifier.height(24.dp))
        
        if (isMediaLobby) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Text(
                    text = if (isGroupVoice) {
                        "Group Voice Active: 48 kHz Opus VoIP with built-in in-band FEC over Direct UDP (WS fallback)."
                    } else {
                        "Media Lobby Active: Stereo Opus CELT (low-delay) over Direct UDP with adaptive 1-frame RED."
                    },
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (!isMediaLobby || isGroupVoice) {
            Text("Audio Settings", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(16.dp))
        
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Noise Suppression (NS)")
                Switch(
                    checked = nsEnabled,
                    onCheckedChange = { 
                        nsEnabled = it
                        prefs.edit().putBoolean("ns_enabled", it).apply()
                    },
                    enabled = isHost
                )
            }
            
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Acoustic Echo Cancellation (AEC)")
                Switch(
                    checked = aecEnabled,
                    onCheckedChange = { 
                        aecEnabled = it
                        prefs.edit().putBoolean("aec_enabled", it).apply()
                    },
                    enabled = isHost
                )
            }
            
            if (!isGroupVoice) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Bluetooth Mic vs Music Quality")
                        Text(
                            text = if (bluetoothMic) "Using Earbud Mic (Drops music quality)" else "Using Phone Mic (High music quality)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = bluetoothMic,
                        onCheckedChange = { 
                            bluetoothMic = it
                            prefs.edit().putBoolean("bluetooth_mic", it).apply()
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(if (isGroupVoice) "Silence Gate (DTX)" else "Opus DTX (Bandwidth Saver)")
                    Text(
                        text = "Halts transmission during silence",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = opusDtx,
                    onCheckedChange = { 
                        opusDtx = it
                        prefs.edit().putBoolean("opus_dtx", it).apply()
                    },
                    enabled = isHost,
                    modifier = Modifier.testTag("switch_opus_dtx")
                )
            }
            
            if (isGroupVoice && opusDtx) {
                Spacer(modifier = Modifier.height(16.dp))
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Silence Gate Threshold")
                        val label = when {
                            dtxThreshold < 30f -> "Very Sensitive (${dtxThreshold.roundToInt()})"
                            dtxThreshold < 80f -> "Normal (${dtxThreshold.roundToInt()})"
                            dtxThreshold < 150f -> "Firm (${dtxThreshold.roundToInt()})"
                            else -> "Strict (${dtxThreshold.roundToInt()})"
                        }
                        Text(label, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = dtxThreshold,
                        onValueChange = { 
                            dtxThreshold = it
                        },
                        onValueChangeFinished = {
                            prefs.edit().putFloat("dtx_threshold", dtxThreshold).apply()
                        },
                        valueRange = 10f..250f,
                        enabled = isHost
                    )
                    Text(
                        text = "Adjust to prevent your audio from cutting out or stuttering while speaking.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            if (!isGroupVoice) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Dynamic Quality Adjustment")
                        Text(
                            text = "Auto-adjusts bitrate based on connection health (1-on-1 only)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = dynamicBitrateEnabled,
                        onCheckedChange = { 
                            dynamicBitrateEnabled = it
                            prefs.edit().putBoolean("dynamic_bitrate_enabled", it).apply()
                        },
                        enabled = isHost
                    )
                }
                
                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Ultra-Low Latency (10ms frames)")
                        Text(
                            text = "Uses 10ms WebRTC Opus frames instead of 20ms (renegotiates live)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = opusLowLatency10ms,
                        onCheckedChange = {
                            opusLowLatency10ms = it
                            prefs.edit().putBoolean("opus_low_latency_10ms", it).apply()
                        },
                        enabled = isHost,
                        modifier = Modifier.testTag("switch_opus_low_latency_10ms")
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(if (dynamicBitrateEnabled) "Max Opus Bitrate (Ceiling)" else "Opus Bitrate (Quality)")
                        val currentBitrateVal = bitrateOptions[currentBitrateIndex.roundToInt()]
                        val label = "${currentBitrateVal / 1000} kbps"
                        Text(label, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = currentBitrateIndex,
                        onValueChange = { 
                            currentBitrateIndex = it
                        },
                        onValueChangeFinished = {
                            val index = currentBitrateIndex.roundToInt()
                            val selectedBitrate = bitrateOptions[index]
                            prefs.edit().putInt("opus_bitrate", selectedBitrate).apply()
                        },
                        valueRange = 0f..7f,
                        steps = 6,
                        enabled = isHost
                    )
                    Text(
                        text = if (dynamicBitrateEnabled) "Auto-scales up to this ceiling (8-128 kbps) with silent DTX recovery probes."
                               else "Snaps to: 8, 16, 24, 32, 48, 64, 96, or 128 kbps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Group Audio Quality (Opus 48 kHz)")
                        val currentRateVal = groupBitrateOptions[currentGroupBitrateIndex.roundToInt()]
                        val rateLabel = when (currentRateVal) {
                            16000 -> "Low (16 kbps)"
                            24000 -> "Medium (24 kbps)"
                            32000 -> "High (32 kbps)"
                            48000 -> "Ultra (48 kbps)"
                            else -> "${currentRateVal / 1000} kbps"
                        }
                        Text(rateLabel, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = currentGroupBitrateIndex,
                        onValueChange = { 
                            currentGroupBitrateIndex = it
                        },
                        onValueChangeFinished = {
                            val index = currentGroupBitrateIndex.roundToInt()
                            val selectedRate = groupBitrateOptions[index]
                            prefs.edit().putInt("group_opus_bitrate", selectedRate).apply()
                        },
                        valueRange = 0f..3f,
                        steps = 2,
                        enabled = isHost
                    )
                    Text(
                        text = "48 kHz Opus VoIP with built-in FEC (8x-24x less bandwidth than raw PCM).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (isMediaLobby && !isGroupVoice) {
            Text("Media Streaming Settings", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Ultra-Low Latency Media (5ms frames)")
                    Text(
                        text = "Live switch (no resync): 5ms (~7.5ms delay) vs 10ms default (halves Wi-Fi packets)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = media5msEnabled,
                    onCheckedChange = {
                        media5msEnabled = it
                        prefs.edit().putInt("media_frame_ms", if (it) 5 else 10).apply()
                    },
                    enabled = isHost,
                    modifier = Modifier.testTag("switch_media_5ms")
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Media Opus Bitrate")
                    val mbps = mediaBitrateOptions[currentMediaBitrateIndex.roundToInt()] / 1000
                    Text("$mbps kbps", color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = currentMediaBitrateIndex,
                    onValueChange = { currentMediaBitrateIndex = it },
                    onValueChangeFinished = {
                        val selected = mediaBitrateOptions[currentMediaBitrateIndex.roundToInt()]
                        prefs.edit().putInt("media_opus_bitrate", selected).apply()
                    },
                    valueRange = 0f..4f,
                    steps = 3,
                    enabled = isHost
                )
                Text(
                    text = "Stereo Opus CELT (48 kHz) with automatic 1-frame RED when packet loss > 1%.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
        }

        val isDirectUdpMedia = isMediaLobby && isBidirectional && !isGroupVoice
        if (isMediaLobby && !isDirectUdpMedia) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Max Participants")
                    Text("$maxParticipants people", color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = maxParticipants.toFloat(),
                    onValueChange = { 
                        val maxVal = it.roundToInt()
                        maxParticipants = maxVal
                    },
                    onValueChangeFinished = {
                        prefs.edit().putInt("max_participants", maxParticipants).apply()
                    },
                    valueRange = 2f..8f,
                    steps = 5,
                    enabled = isHost,
                    modifier = Modifier.testTag("slider_max_participants")
                )
                Text(
                    text = "Includes the host. Higher limits may reduce Wi-Fi Aware reliability.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Max Participants", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("2 people (Fixed)", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    text = if (isDirectUdpMedia) {
                        "Bidirectional Media is limited to 2 participants for high-quality peer-to-peer audio."
                    } else {
                        "Direct Voice is limited to 2 participants for high-quality peer-to-peer audio."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (!isMediaLobby || isGroupVoice) {
            Spacer(modifier = Modifier.height(24.dp))
            Text("Experimental Features", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(16.dp))
            
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Bluetooth Button Push-To-Talk")
                    Text(
                        text = "Use earbud play/pause button to toggle mute",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = hardwarePtt,
                    onCheckedChange = { 
                        hardwarePtt = it
                        prefs.edit().putBoolean("hardware_ptt", it).apply()
                    },
                    modifier = Modifier.testTag("switch_hardware_ptt")
                )
            }
        }
        
        Spacer(modifier = Modifier.height(32.dp))
        
        Button(
            onClick = onBackClick,
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) {
            Text("Save & Back")
        }
    }
}
