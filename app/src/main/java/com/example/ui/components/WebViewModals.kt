package com.example.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.data.scraper.LinkedInScraper
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.net.URLDecoder
import kotlin.math.abs

private const val MOBILE_CHROME_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36"

enum class AuthWebViewPlatform(
    val title: String,
    val loginUrl: String,
    val cookieDomains: List<String>,
    val userAgent: String
) {
    LINKEDIN(
        title = "LinkedIn Session Login",
        loginUrl = "https://www.linkedin.com/login?fromSignIn=true&trk=guest_homepage-basic_nav-header-signin",
        cookieDomains = listOf("https://www.linkedin.com", "https://linkedin.com"),
        userAgent = MOBILE_CHROME_UA
    ),
    GLASSDOOR(
        title = "Glassdoor Session Login",
        loginUrl = "https://www.glassdoor.com/member/profile/login",
        cookieDomains = listOf("https://www.glassdoor.com", "https://www.glassdoor.co.in"),
        userAgent = LinkedInScraper.DEFAULT_DESKTOP_UA
    )
}

private fun collectMergedCookies(cookieManager: CookieManager, domains: List<String>): String {
    val cookieMap = LinkedHashMap<String, String>()
    domains.forEach { domain ->
        cookieManager.getCookie(domain)
            .orEmpty()
            .split(";")
            .map { it.trim() }
            .filter { it.contains("=") }
            .forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = pair.substring(0, idx).trim()
                    val value = pair.substring(idx + 1).trim()
                    if (key.isNotEmpty()) cookieMap[key] = value
                }
            }
    }
    return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun AuthSessionWebViewDialog(
    platform: AuthWebViewPlatform,
    onAuthenticated: (cookies: String, userAgent: String) -> Unit,
    onDismiss: () -> Unit
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf(platform.loginUrl) }
    var capturedUserAgent by remember { mutableStateOf(platform.userAgent) }
    var detected by remember { mutableStateOf(false) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var statusHint by remember { mutableStateOf("Loading login page...") }
    var showManualCookieDialog by remember { mutableStateOf(false) }
    var manualCookieInput by remember { mutableStateOf("") }

    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val isKeyboardOpen by remember(imeInsets, density) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    val currentKeyboardOpen by rememberUpdatedState(isKeyboardOpen)

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.onPause()
                webViewRef?.destroy()
            }
            webViewRef = null
        }
    }

    LaunchedEffect(isKeyboardOpen, webViewRef) {
        val overflowValue = if (isKeyboardOpen) "hidden" else ""
        webViewRef?.evaluateJavascript(
            """
            (function() {
              try {
                if (document.documentElement) document.documentElement.style.overflow = '$overflowValue';
                if (document.body) document.body.style.overflow = '$overflowValue';
              } catch(e) {}
            })();
            """.trimIndent(),
            null
        )
    }

    // Poll CookieManager every second for session cookies (li_at / Glassdoor auth tokens)
    LaunchedEffect(platform, detected) {
        if (detected) return@LaunchedEffect
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)

        while (!detected) {
            delay(1000)
            cookieManager.flush()
            val cookies = collectMergedCookies(cookieManager, platform.cookieDomains)
            val urlLower = currentUrl.lowercase()

            val isAuthenticated = when (platform) {
                AuthWebViewPlatform.LINKEDIN -> {
                    cookies.contains("li_at=")
                }
                AuthWebViewPlatform.GLASSDOOR -> {
                    val hasAuthCookie = listOf("at=", "as_at=", "GD_SESSION_ID=", "gdId=")
                        .any { cookies.contains(it) }
                    val isPostLoginPath = listOf("/job", "/member", "/feed", "/community", "/reviews")
                        .any { urlLower.contains(it) } &&
                        !urlLower.contains("/login") &&
                        !urlLower.contains("challenge") &&
                        !urlLower.contains("cloudflare")
                    hasAuthCookie || (isPostLoginPath && cookies.isNotBlank())
                }
            }

            if (isAuthenticated) {
                detected = true
                onAuthenticated(cookies, capturedUserAgent)
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(
                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
            ),
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = platform.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (detected) "Session captured!" else statusHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("close_auth_webview_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.content_desc_close))
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { showManualCookieDialog = true },
                            modifier = Modifier.testTag("manual_cookie_entry_button")
                        ) {
                            Icon(Icons.Default.Key, contentDescription = "Paste cookie manually")
                        }
                        IconButton(
                            onClick = {
                                pageError = null
                                statusHint = "Reloading..."
                                webViewRef?.loadUrl(platform.loginUrl)
                            },
                            modifier = Modifier.testTag("reload_auth_webview_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload page")
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars
                            .union(WindowInsets.ime)
                            .only(WindowInsetsSides.Bottom)
                    )
            ) {
                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                pageError?.let { errMsg ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = errMsg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    pageError = null
                                    webViewRef?.loadUrl(platform.loginUrl)
                                }
                            ) {
                                Text("Retry")
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                webViewRef = this
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                isFocusable = true
                                isFocusableInTouchMode = true

                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)

                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.loadsImagesAutomatically = true
                                settings.allowContentAccess = true
                                settings.javaScriptCanOpenWindowsAutomatically = true
                                settings.setSupportMultipleWindows(false)
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                // Critical: remove "; wv" Android WebView marker so LinkedIn does not serve a blank screen
                                settings.userAgentString = platform.userAgent
                                capturedUserAgent = settings.userAgentString

                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                        if (newProgress in 1..99) {
                                            statusHint = "Loading ($newProgress%)..."
                                        }
                                    }
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        pageError = null
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            statusHint = "Loading ${url.substringAfter("://").substringBefore("/")}..."
                                        }
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val urlStr = request?.url?.toString().orEmpty()
                                        if (urlStr.startsWith("http://") || urlStr.startsWith("https://")) {
                                            currentUrl = urlStr
                                            return false
                                        }
                                        // Handle Android intent:// fallback URLs instead of leaving the WebView blank
                                        if (urlStr.startsWith("intent://")) {
                                            val fallback = Regex("S\\.browser_fallback_url=([^;]+)")
                                                .find(urlStr)?.groupValues?.getOrNull(1)
                                            if (!fallback.isNullOrBlank()) {
                                                val decoded = runCatching { URLDecoder.decode(fallback, "UTF-8") }.getOrNull()
                                                if (!decoded.isNullOrBlank() && decoded.startsWith("http")) {
                                                    view?.loadUrl(decoded)
                                                }
                                            }
                                        }
                                        // Block native app deep-links (linkedin://, market://) so WebView stays on login page
                                        return true
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            statusHint = "Sign in to capture session cookies"
                                        }
                                        val overflowValue = if (currentKeyboardOpen) "hidden" else ""
                                        view?.evaluateJavascript(
                                            """
                                            try {
                                              Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
                                              if (document.documentElement) document.documentElement.style.overflow = '$overflowValue';
                                              if (document.body) document.body.style.overflow = '$overflowValue';
                                            } catch(e) {}
                                            """.trimIndent(),
                                            null
                                        )
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            val desc = error?.description?.toString().orEmpty()
                                            pageError = "Could not load page: ${desc.ifBlank { "Network error" }}"
                                            statusHint = "Load failed — tap Retry"
                                        }
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        errorResponse: WebResourceResponse?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            val code = errorResponse?.statusCode ?: 0
                                            if (code >= 400) {
                                                pageError = "Server returned HTTP $code. Tap Retry or use the Key icon to paste cookies."
                                                statusHint = "HTTP $code"
                                            }
                                        }
                                    }
                                }

                                val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
                                var downX = 0f
                                var downY = 0f
                                var scrollBlockedForGesture = false

                                setOnTouchListener { v, event ->
                                    if (!currentKeyboardOpen) {
                                        scrollBlockedForGesture = false
                                        return@setOnTouchListener false
                                    }
                                    when (event.actionMasked) {
                                        MotionEvent.ACTION_DOWN -> {
                                            downX = event.x
                                            downY = event.y
                                            scrollBlockedForGesture = false
                                            false
                                        }
                                        MotionEvent.ACTION_MOVE -> {
                                            if (scrollBlockedForGesture) {
                                                true
                                            } else {
                                                val dx = abs(event.x - downX)
                                                val dy = abs(event.y - downY)
                                                if (dx > touchSlop || dy > touchSlop) {
                                                    scrollBlockedForGesture = true
                                                    val cancelEvent = MotionEvent.obtain(event).apply {
                                                        action = MotionEvent.ACTION_CANCEL
                                                    }
                                                    v.onTouchEvent(cancelEvent)
                                                    cancelEvent.recycle()
                                                    true
                                                } else {
                                                    false
                                                }
                                            }
                                        }
                                        MotionEvent.ACTION_UP -> {
                                            if (scrollBlockedForGesture) {
                                                scrollBlockedForGesture = false
                                                true
                                            } else {
                                                false
                                            }
                                        }
                                        MotionEvent.ACTION_CANCEL -> {
                                            scrollBlockedForGesture = false
                                            false
                                        }
                                        else -> false
                                    }
                                }

                                loadUrl(platform.loginUrl)
                            }
                        },
                        update = { webView ->
                            webView.isVerticalScrollBarEnabled = !isKeyboardOpen
                            webView.isHorizontalScrollBarEnabled = !isKeyboardOpen
                            webView.overScrollMode = if (isKeyboardOpen) {
                                View.OVER_SCROLL_NEVER
                            } else {
                                View.OVER_SCROLL_IF_CONTENT_SCROLLS
                            }
                        }
                    )
                }

                Surface(
                    tonalElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (platform == AuthWebViewPlatform.LINKEDIN) {
                                "Sign in above (or tap Key icon to paste li_at cookie)."
                            } else {
                                "Cookies are stored encrypted in Android Keystore."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val cm = CookieManager.getInstance()
                                cm.flush()
                                val cookies = collectMergedCookies(cm, platform.cookieDomains)
                                if (cookies.isNotBlank()) {
                                    detected = true
                                    onAuthenticated(cookies, capturedUserAgent)
                                } else {
                                    pageError = "No session cookies detected yet. Finish logging in or tap the Key icon to paste manually."
                                }
                            },
                            modifier = Modifier.testTag("manual_capture_session_button")
                        ) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Save Session")
                        }
                    }
                }
            }
        }
    }

    if (showManualCookieDialog) {
        AlertDialog(
            onDismissRequest = { showManualCookieDialog = false },
            title = {
                Text(
                    if (platform == AuthWebViewPlatform.LINKEDIN) {
                        "Paste LinkedIn li_at Cookie"
                    } else {
                        "Paste Glassdoor Cookie Header"
                    }
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (platform == AuthWebViewPlatform.LINKEDIN) {
                            "Paste either the raw li_at value or full Cookie header string from your browser."
                        } else {
                            "Paste the Cookie header string from an authenticated Glassdoor browser session."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = manualCookieInput,
                        onValueChange = { manualCookieInput = it },
                        label = { Text("Cookie / li_at value") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = manualCookieInput.trim()
                        if (trimmed.isNotEmpty()) {
                            val normalized = if (platform == AuthWebViewPlatform.LINKEDIN && !trimmed.contains("=")) {
                                "li_at=$trimmed"
                            } else {
                                trimmed
                            }
                            showManualCookieDialog = false
                            detected = true
                            onAuthenticated(normalized, capturedUserAgent)
                        }
                    }
                ) {
                    Text("Save Encrypted")
                }
            },
            dismissButton = {
                TextButton(onClick = { showManualCookieDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/**
 * In-app WebView JS-bridge fallback for fetching full job descriptions from JS-rendered,
 * Next.js RSC, or Cloudflare-protected postings when initial HTTP description is sparse.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FetchFullJdWebViewDialog(
    jobTitle: String,
    jobUrl: String,
    onExtracted: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.onPause()
                webViewRef?.destroy()
            }
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Fetch Full JD", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = jobTitle,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.content_desc_close))
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                pageError = null
                                webViewRef?.loadUrl(jobUrl)
                            },
                            modifier = Modifier.testTag("reload_jd_webview_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload page")
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                pageError?.let { errMsg ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = errMsg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    pageError = null
                                    webViewRef?.loadUrl(jobUrl)
                                }
                            ) {
                                Text("Retry")
                            }
                        }
                    }
                }

                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            settings.userAgentString = LinkedInScraper.DEFAULT_DESKTOP_UA
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    pageError = null
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    view?.evaluateJavascript(
                                        "try { Object.defineProperty(navigator, 'webdriver', { get: () => undefined }); } catch(e) {}",
                                        null
                                    )
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        val desc = error?.description?.toString().orEmpty()
                                        pageError = "Could not load page: ${desc.ifBlank { "Network error" }}"
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        val code = errorResponse?.statusCode ?: 0
                                        if (code >= 400) {
                                            pageError = "Server returned HTTP $code. Tap Retry or close."
                                        }
                                    }
                                }
                            }
                            loadUrl(jobUrl)
                        }
                    }
                )

                Surface(tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Button(
                            onClick = {
                                val js = """
                                    (function() {
                                      var sel = [
                                        '.jobs-description__content',
                                        '#job-details',
                                        '.show-more-less-html__markup',
                                        '[class*="JobDetails_jobDescription"]',
                                        '[data-test="description"]',
                                        'main',
                                        'article'
                                      ];
                                      for (var i = 0; i < sel.length; i++) {
                                        var el = document.querySelector(sel[i]);
                                        if (el && el.innerText && el.innerText.trim().length > 120) {
                                          return el.innerText.trim();
                                        }
                                      }
                                      return (document.body && document.body.innerText) ? document.body.innerText.trim().slice(0, 8000) : '';
                                    })();
                                """.trimIndent()
                                webViewRef?.evaluateJavascript(js) { rawJsonStr ->
                                    val decoded = runCatching {
                                        if (rawJsonStr != null && rawJsonStr != "null") {
                                            JSONObject("""{"t":$rawJsonStr}""").getString("t")
                                        } else ""
                                    }.getOrDefault("")
                                    onExtracted(decoded)
                                    onDismiss()
                                }
                            },
                            modifier = Modifier.testTag("extract_jd_from_webview_button")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Extract Full JD")
                        }
                    }
                }
            }
        }
    }
}
