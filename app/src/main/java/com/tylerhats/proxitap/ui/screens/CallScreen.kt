package com.tylerhats.proxitap.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.tylerhats.proxitap.audio.AudioRoute
import com.tylerhats.proxitap.audio.PeerQuality
import com.tylerhats.proxitap.audio.RawParticipant
import java.util.Locale

@Composable
fun CallScreen(
    isHost: Boolean,
    isMuted: Boolean,
    isSpeaking: Boolean = false,
    isConnecting: Boolean = false,
    isReconnecting: Boolean = false,
    isMediaLobby: Boolean = false,
    isGroupVoice: Boolean = false,
    isBidirectional: Boolean = false,
    audioRoute: AudioRoute = AudioRoute.EARPIECE,
    participants: List<String> = emptyList(),
    rawParticipants: List<RawParticipant> = emptyList(),
    speakingPeers: Set<String> = emptySet(),
    peerQualities: Map<String, PeerQuality> = emptyMap(),
    stats: Map<String, String> = emptyMap(),
    onAudioRouteToggle: () -> Unit = {},
    onMuteToggle: () -> Unit,
    onEndCallClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onWebPlayerClick: () -> Unit,
    onShowQrCodeClick: (() -> Unit)? = null
) {
    var showExitConfirmation by remember { mutableStateOf(false) }

    BackHandler {
        if (isConnecting) {
            onEndCallClick()
        } else {
            showExitConfirmation = true
        }
    }

    val infiniteTransition = rememberInfiniteTransition()
    val ringScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (isSpeaking && !isReconnecting && !isConnecting) 1.2f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        )
    )
    val ringAlpha by infiniteTransition.animateFloat(
        initialValue = 0.5f,
        targetValue = if (isSpeaking && !isReconnecting && !isConnecting) 0f else 0.5f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        )
    )

    var showDialogForPeerId by remember { mutableStateOf<Pair<String, String>?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isHost) "Host Lobby" else "Connected",
                style = MaterialTheme.typography.titleLarge
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                val isGroupStyle = isGroupVoice || (isMediaLobby && !isBidirectional)
                if (!isGroupStyle) {
                    val remoteRp = rawParticipants.withIndex().firstOrNull { (idx, rp) ->
                        val displayName = participants.getOrNull(idx) ?: ""
                        val itemIsMe = displayName.contains("(You)") || (rp.id == "HOST" && isHost)
                        !itemIsMe
                    }?.value
                    if (remoteRp != null) {
                        val quality = peerQualities[remoteRp.id]
                        SignalStrengthIndicator(
                            quality = quality,
                            modifier = Modifier.padding(end = 8.dp),
                            onClick = {
                                showDialogForPeerId = remoteRp.id to remoteRp.name
                            }
                        )
                    }
                }
                if (isHost && onShowQrCodeClick != null) {
                    IconButton(onClick = onShowQrCodeClick) {
                        Text("QR")
                    }
                }
                IconButton(onClick = onSettingsClick) {
                    Text("⚙️")
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(200.dp)
        ) {
            if (isSpeaking && !isReconnecting && !isConnecting) {
                Box(
                    modifier = Modifier
                        .size(160.dp)
                        .scale(ringScale)
                        .border(4.dp, MaterialTheme.colorScheme.primary.copy(alpha = ringAlpha), CircleShape)
                )
            }

            Box(
                modifier = Modifier
                    .size(160.dp)
                    .clip(CircleShape)
                    .background(if (isReconnecting || isConnecting) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                if (isReconnecting || isConnecting) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (isMediaLobby && !isGroupVoice) {
                    Text(
                        text = "MEDIA",
                        style = MaterialTheme.typography.displayMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                } else {
                    Text(
                        text = "PT",
                        style = MaterialTheme.typography.displayLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(32.dp))
        Text(
            text = when {
                isConnecting -> "Connecting..."
                isReconnecting -> "Reconnecting..."
                isGroupVoice -> "Group Voice Active"
                isMediaLobby -> "Media Broadcasting Active"
                else -> "Voice Active"
            },
            style = MaterialTheme.typography.bodyLarge,
            color = if (isReconnecting || isConnecting) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.secondary
        )

        if (participants.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            Text("Participants", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .heightIn(max = 150.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                items(participants.size) { index ->
                    val rawName = participants[index]
                    val rpItem = rawParticipants.getOrNull(index)
                    val isMe = rawName.contains("(You)") || (rpItem != null && rpItem.id == "HOST" && isHost)
                    val isItemSpeaking = rpItem != null && rpItem.id in speakingPeers
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isItemSpeaking) MaterialTheme.colorScheme.primary
                                        else Color.Transparent
                                    )
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = rawName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isItemSpeaking) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val isGroupStyle = isGroupVoice || (isMediaLobby && !isBidirectional)
                        if (!isMe && isGroupStyle && rpItem != null) {
                            val quality = peerQualities[rpItem.id]
                            SignalStrengthIndicator(
                                quality = quality,
                                onClick = {
                                    showDialogForPeerId = rpItem.id to rpItem.name
                                }
                            )
                        }
                    }
                }
            }
        }

        var showStats by remember { mutableStateOf(false) }
        val statEntries = remember(stats) { stats.entries.toList() }

        if ((isHost && stats.isNotEmpty()) || (isMediaLobby && !isGroupVoice)) {
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isHost && stats.isNotEmpty()) {
                    OutlinedButton(onClick = { showStats = !showStats }) {
                        Text(if (showStats) "Hide Diagnostics" else "View Diagnostics")
                    }
                }
                if (isMediaLobby && !isGroupVoice) {
                    Button(
                        onClick = onWebPlayerClick,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Text("🌐 Web Player")
                    }
                }
            }
        }

        if (isHost && statEntries.isNotEmpty() && showStats) {
            Spacer(modifier = Modifier.height(8.dp))
            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .background(MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(8.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                    .padding(12.dp)
            ) {
                items(statEntries.size) { index ->
                    val entry = statEntries[index]
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(entry.key, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(entry.value, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    if (index < statEntries.size - 1) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 32.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            FloatingActionButton(
                onClick = onAudioRouteToggle,
                modifier = Modifier.size(80.dp),
                containerColor = if (audioRoute != AudioRoute.EARPIECE) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            ) {
                Text(audioRoute.label)
            }
            if (!isMediaLobby || isGroupVoice) {
                FloatingActionButton(
                    onClick = onMuteToggle,
                    modifier = Modifier.size(80.dp),
                    containerColor = if (isMuted) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(if (isMuted) "Unmute" else "Mute")
                }
            }

            if (showExitConfirmation) {
                AlertDialog(
                    onDismissRequest = { showExitConfirmation = false },
                    title = { Text(if (isHost) "End Call?" else "Leave Call?") },
                    text = {
                        Text(
                            if (isHost) "Ending the call will disconnect all participants and return to the home screen."
                            else "Are you sure you want to leave the call and return to the home screen?"
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                showExitConfirmation = false
                                onEndCallClick()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text(if (isHost) "End Call" else "Leave")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showExitConfirmation = false }) {
                            Text("Cancel")
                        }
                    }
                )
            }

            FloatingActionButton(
                onClick = { showExitConfirmation = true },
                modifier = Modifier.size(80.dp),
                containerColor = MaterialTheme.colorScheme.error
            ) {
                Text(if (isHost) "End Call" else "Leave", color = MaterialTheme.colorScheme.onError)
            }
        }
    }

    if (showDialogForPeerId != null) {
        val (peerId, name) = showDialogForPeerId!!
        val q = peerQualities[peerId]
        AlertDialog(
            onDismissRequest = { showDialogForPeerId = null },
            title = { Text(name) },
            text = {
                Column {
                    Text("Latency (Ping RTT): ${q?.pingMs?.let { "$it ms" } ?: "Measuring..."}")
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Packet Loss Rate: ${q?.packetLossRate?.let { String.format(Locale.US, "%.1f%%", it) } ?: "Measuring..."}")
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Audio Bitrate: ${q?.bitrateBps?.let { "${it / 1000} kbps" } ?: "Measuring..."}")
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialogForPeerId = null }) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
fun SignalStrengthIndicator(
    quality: PeerQuality?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val ping = quality?.pingMs
    val loss = quality?.packetLossRate

    val (bars, color) = when {
        ping == null || loss == null -> 0 to Color.Gray
        ping > 150 || loss > 5f -> 1 to Color(0xFFEF5350)
        ping > 50 || loss > 1f -> 2 to Color(0xFFFFB74D)
        else -> 3 to Color(0xFF66BB6A)
    }

    Canvas(
        modifier = modifier
            .size(24.dp)
            .clickable(onClick = onClick)
    ) {
        val width = size.width
        val height = size.height
        val barWidth = width / 7f
        val gap = width / 7f

        for (i in 0 until 3) {
            val barHeight = height * ((i + 1) / 3f)
            val x = i * (barWidth + gap) + gap
            val y = height - barHeight

            val barColor = if (i < bars) color else Color.Gray.copy(alpha = 0.3f)

            drawRect(
                color = barColor,
                topLeft = androidx.compose.ui.geometry.Offset(x, y),
                size = androidx.compose.ui.geometry.Size(barWidth, barHeight)
            )
        }
    }
}
