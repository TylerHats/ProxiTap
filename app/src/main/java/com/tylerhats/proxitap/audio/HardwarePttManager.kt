package com.tylerhats.proxitap.audio

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.util.Log
import android.view.KeyEvent

class HardwarePttManager(
    context: Context,
    private val onToggleMute: () -> Unit
) {
    private val lock = Any()
    private var mediaSession: MediaSession? = null

    @Volatile
    private var isVoiceCallActive: Boolean = false
    @Volatile
    private var isReleased: Boolean = false

    @Volatile
    var isHardwarePttEnabled: Boolean = false
        set(value) {
            synchronized(lock) {
                field = value
                updateSessionActiveStateLocked()
            }
        }

    init {
        val session = MediaSession(context, "ProxiTap_PTT")
        val state = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE
            )
            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .build()
        session.setPlaybackState(state)

        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                if (isReleased || !isVoiceCallActive || !isHardwarePttEnabled) {
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }

                if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                    when (keyEvent.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        KeyEvent.KEYCODE_HEADSETHOOK -> {
                            Log.d("HardwarePtt", "Headset/Earbud media button pressed — toggling mute")
                            onToggleMute()
                            return true
                        }
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        mediaSession = session
    }

    private fun updateSessionActiveStateLocked() {
        val session = mediaSession ?: return
        if (isReleased) return
        val desiredActive = isVoiceCallActive && isHardwarePttEnabled
        try {
            if (session.isActive != desiredActive) {
                session.isActive = desiredActive
            }
        } catch (_: Exception) {}
    }

    fun start() {
        synchronized(lock) {
            if (isReleased) return
            isVoiceCallActive = true
            updateSessionActiveStateLocked()
        }
    }

    fun stop() {
        synchronized(lock) {
            isVoiceCallActive = false
            updateSessionActiveStateLocked()
        }
    }

    fun release() {
        synchronized(lock) {
            if (isReleased) return
            isReleased = true
            isVoiceCallActive = false
            val session = mediaSession
            mediaSession = null
            if (session != null) {
                try {
                    session.isActive = false
                } catch (_: Exception) {}
                try {
                    session.setCallback(null)
                } catch (_: Exception) {}
                try {
                    session.release()
                } catch (_: Exception) {}
            }
        }
    }
}
