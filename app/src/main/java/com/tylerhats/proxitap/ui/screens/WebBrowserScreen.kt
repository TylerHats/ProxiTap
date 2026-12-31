package com.tylerhats.proxitap.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class Bookmark(val title: String, val url: String)

private const val MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private fun getBookmarks(context: Context): List<Bookmark> {
    val prefs = context.getSharedPreferences("ProxiTapWebBookmarks", Context.MODE_PRIVATE)
    val bookmarksJson = prefs.getString("bookmarks", null) ?: return listOf(
        Bookmark("TikTok", "https://www.tiktok.com"),
        Bookmark("YouTube", "https://m.youtube.com"),
        Bookmark("SoundCloud", "https://m.soundcloud.com")
    )
    return try {
        val arr = JSONArray(bookmarksJson)
        val list = mutableListOf<Bookmark>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(Bookmark(obj.getString("title"), obj.getString("url")))
        }
        list
    } catch (_: Exception) {
        emptyList()
    }
}

private fun saveBookmarks(context: Context, bookmarks: List<Bookmark>) {
    val prefs = context.getSharedPreferences("ProxiTapWebBookmarks", Context.MODE_PRIVATE)
    val arr = JSONArray()
    for (b in bookmarks) {
        val obj = JSONObject()
        obj.put("title", b.title)
        obj.put("url", b.url)
        arr.put(obj)
    }
    prefs.edit().putString("bookmarks", arr.toString()).apply()
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebBrowserScreen(
    initialUrl: String? = null,
    loadTrigger: Int = 0,
    onCloseClick: () -> Unit
) {
    val context = LocalContext.current
    var bookmarks by remember { mutableStateOf(getBookmarks(context)) }
    var currentUrl by remember { mutableStateOf("pt://newtab") }
    var urlInput by remember { mutableStateOf("") }
    var isDesktopMode by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    val webViewRef = remember { mutableStateOf<WebView?>(null) }
    var lastHandledTrigger by remember { mutableIntStateOf(0) }
    var pendingTargetUrl by remember { mutableStateOf<String?>(null) }
    var abortedUrlToIgnore by remember { mutableStateOf<String?>(null) }

    val isBookmarked = remember(currentUrl, bookmarks) {
        bookmarks.any { it.url.trimEnd('/') == currentUrl.trimEnd('/') }
    }

    val loadUrlOrSearch = { input: String ->
        val trimmed = input.trim()
        if (trimmed.isNotEmpty()) {
            val url = when {
                trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
                else -> "https://www.google.com/search?q=" + URLEncoder.encode(trimmed, "UTF-8")
            }
            val wv = webViewRef.value
            val prevUrl = wv?.url
            if (!prevUrl.isNullOrBlank() && prevUrl != url) {
                abortedUrlToIgnore = prevUrl
            }
            pendingTargetUrl = url
            wv?.stopLoading()
            wv?.loadUrl(url)
            currentUrl = url
            urlInput = url
        }
    }

    LaunchedEffect(initialUrl, loadTrigger, webViewRef.value) {
        val target = initialUrl
        val wv = webViewRef.value
        if (!target.isNullOrBlank() && wv != null && loadTrigger > 0 && loadTrigger != lastHandledTrigger) {
            lastHandledTrigger = loadTrigger
            val prevUrl = wv.url
            if (!prevUrl.isNullOrBlank() && prevUrl != target) {
                abortedUrlToIgnore = prevUrl
            }
            pendingTargetUrl = target
            urlInput = target
            currentUrl = target
            wv.stopLoading()
            wv.loadUrl(target)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {}
            try {
                webViewRef.value?.destroy()
            } catch (_: Exception) {}
            webViewRef.value = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        if (webViewRef.value?.canGoBack() == true) {
                            webViewRef.value?.goBack()
                        } else {
                            pendingTargetUrl = null
                            abortedUrlToIgnore = null
                            webViewRef.value?.stopLoading()
                            webViewRef.value?.loadUrl("about:blank")
                            currentUrl = "pt://newtab"
                            urlInput = ""
                        }
                    }
                ) {
                    Text("◀")
                }
                IconButton(
                    onClick = { webViewRef.value?.goForward() },
                    enabled = canGoForward
                ) {
                    Text("▶")
                }
                IconButton(
                    onClick = {
                        if (currentUrl != "pt://newtab") {
                            webViewRef.value?.reload()
                        }
                    }
                ) {
                    Text("🔄")
                }
                IconButton(
                    onClick = {
                        pendingTargetUrl = null
                        abortedUrlToIgnore = null
                        webViewRef.value?.stopLoading()
                        currentUrl = "pt://newtab"
                        urlInput = ""
                        canGoForward = webViewRef.value?.canGoForward() == true
                        webViewRef.value?.loadUrl("about:blank")
                    }
                ) {
                    Text("🏠")
                }

                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp),
                    placeholder = { Text("Search or type URL", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { loadUrlOrSearch(urlInput) }),
                    colors = TextFieldDefaults.outlinedTextFieldColors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    shape = RoundedCornerShape(24.dp)
                )

                Spacer(modifier = Modifier.width(4.dp))

                if (currentUrl != "pt://newtab" && currentUrl != "about:blank") {
                    IconButton(
                        onClick = {
                            val current = currentUrl
                            bookmarks = if (isBookmarked) {
                                bookmarks.filterNot { it.url.trimEnd('/') == current.trimEnd('/') }
                            } else {
                                val title = webViewRef.value?.title ?: "Web Page"
                                bookmarks + Bookmark(title, current)
                            }
                            saveBookmarks(context, bookmarks)
                        }
                    ) {
                        Text(if (isBookmarked) "⭐" else "☆")
                    }
                    IconButton(
                        onClick = {
                            isDesktopMode = !isDesktopMode
                        }
                    ) {
                        Text(if (isDesktopMode) "💻" else "📱")
                    }
                }

                IconButton(onClick = onCloseClick) {
                    Text("❌")
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.userAgentString = MOBILE_UA
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)

                            val cookieManager = CookieManager.getInstance()
                            cookieManager.setAcceptCookie(true)
                            cookieManager.setAcceptThirdPartyCookies(this, true)

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    url?.let {
                                        if (it.startsWith("http://") || it.startsWith("https://")) {
                                            if (currentUrl == "pt://newtab" && pendingTargetUrl == null) {
                                                return@let
                                            }
                                            if (pendingTargetUrl == null || it == pendingTargetUrl || it != abortedUrlToIgnore) {
                                                pendingTargetUrl = null
                                                abortedUrlToIgnore = null
                                                currentUrl = it
                                                urlInput = it
                                            }
                                        }
                                    }
                                    canGoForward = view?.canGoForward() == true
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    url?.let {
                                        if (it.startsWith("http://") || it.startsWith("https://")) {
                                            if (currentUrl == "pt://newtab" && pendingTargetUrl == null) {
                                                return@let
                                            }
                                            if (pendingTargetUrl != null && it == abortedUrlToIgnore && it != pendingTargetUrl) {
                                                // Ignore stale completion callback from an aborted previous page load
                                            } else {
                                                pendingTargetUrl = null
                                                abortedUrlToIgnore = null
                                                currentUrl = it
                                                urlInput = it
                                            }
                                        }
                                    }
                                    canGoForward = view?.canGoForward() == true
                                    try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                                }

                                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    canGoForward = view?.canGoForward() == true
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val url = request?.url?.toString() ?: return false
                                    val urlLower = url.lowercase()

                                    // Block known deep-link / app-store attribution redirects so media plays inside Web Player
                                    if (urlLower.contains("onelink.me") ||
                                        urlLower.contains("appsflyer.com") ||
                                        urlLower.contains("play.google.com/store") ||
                                        urlLower.contains("app.link") ||
                                        urlLower.contains("itunes.apple.com") ||
                                        urlLower.contains("adjust.com") ||
                                        urlLower.contains("smart.link")
                                    ) {
                                        Log.d("WebBrowser", "Blocked app-redirect/store URL: $url")
                                        return true
                                    }

                                    // Block non-http schemes (intent://, market://, tiktok://, etc.)
                                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                                        Log.d("WebBrowser", "Blocked non-http deep link redirection: $url")
                                        return true
                                    }

                                    // Allow WebView to handle normal HTTP/HTTPS navigation natively (preserves redirects & history)
                                    return false
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onPermissionRequest(request: PermissionRequest?) {
                                    // Deny web pages requesting mic/camera access inside the shared media player
                                    request?.deny()
                                }
                            }
                        }
                    },
                    update = { webView ->
                        webViewRef.value = webView
                        val targetUA = if (isDesktopMode) DESKTOP_UA else MOBILE_UA
                        if (webView.settings.userAgentString != targetUA) {
                            webView.settings.userAgentString = targetUA
                            webView.settings.useWideViewPort = isDesktopMode
                            webView.settings.loadWithOverviewMode = isDesktopMode
                            webView.reload()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (currentUrl == "pt://newtab" || currentUrl == "about:blank") {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("Bookmarks", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 16.dp))

                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            items(bookmarks) { bookmark ->
                                Card(
                                    onClick = {
                                        urlInput = bookmark.url
                                        loadUrlOrSearch(bookmark.url)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(96.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                                ) {
                                    Box(modifier = Modifier.fillMaxSize()) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(8.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            val icon = when {
                                                bookmark.title.contains("TikTok", ignoreCase = true) -> "🎵"
                                                bookmark.title.contains("YouTube", ignoreCase = true) -> "📺"
                                                bookmark.title.contains("SoundCloud", ignoreCase = true) -> "☁️"
                                                else -> "🌐"
                                            }
                                            Text(icon, style = MaterialTheme.typography.headlineSmall)
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = bookmark.title,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        IconButton(
                                            onClick = {
                                                bookmarks = bookmarks.filterNot { it == bookmark }
                                                saveBookmarks(context, bookmarks)
                                            },
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .size(24.dp)
                                        ) {
                                            Text("×", style = MaterialTheme.typography.bodyLarge, color = Color.Gray)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
