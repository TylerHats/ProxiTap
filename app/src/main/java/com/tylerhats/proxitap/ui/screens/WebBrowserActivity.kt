package com.tylerhats.proxitap.ui.screens

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.tylerhats.proxitap.ui.theme.ProxiTapTheme
import com.tylerhats.proxitap.util.SecurityUtils
import kotlinx.coroutines.flow.MutableStateFlow

private data class IncomingUrlState(
    val url: String? = null,
    val trigger: Int = 0
)

class WebBrowserActivity : ComponentActivity() {

    private val incomingState = MutableStateFlow(IncomingUrlState())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        setContent {
            val nav by incomingState.collectAsState()
            ProxiTapTheme {
                WebBrowserScreen(
                    initialUrl = nav.url,
                    loadTrigger = nav.trigger,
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
        if (intent == null) return
        val extracted = when {
            intent.action == Intent.ACTION_SEND && (intent.type == null || intent.type?.startsWith("text/") == true) -> {
                SecurityUtils.extractFirstHttpUrl(intent.getStringExtra(Intent.EXTRA_TEXT))
            }
            intent.action == Intent.ACTION_VIEW -> {
                SecurityUtils.extractFirstHttpUrl(intent.dataString)
            }
            else -> null
        }
        if (extracted != null) {
            incomingState.value = IncomingUrlState(
                url = extracted,
                trigger = incomingState.value.trigger + 1
            )
        }
    }
}
