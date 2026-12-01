package com.tylerhats.proxitap.ui.screens

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tylerhats.proxitap.ui.theme.ProxiTapTheme
import com.tylerhats.proxitap.util.SecurityUtils

class WebBrowserActivity : ComponentActivity() {

    private var incomingUrl by mutableStateOf<String?>(null)
    private var incomingTrigger by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        setContent {
            ProxiTapTheme {
                WebBrowserScreen(
                    initialUrl = incomingUrl,
                    loadTrigger = incomingTrigger,
                    onCloseClick = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val extracted = SecurityUtils.extractFirstHttpUrl(sharedText)
            if (extracted != null) {
                incomingUrl = extracted
                incomingTrigger++
            }
        }
    }
}
