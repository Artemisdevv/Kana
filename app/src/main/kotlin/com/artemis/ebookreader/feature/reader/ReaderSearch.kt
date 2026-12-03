package com.artemis.ebookreader.feature.reader

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.artemis.ebookreader.R
import com.artemis.ebookreader.ui.Motion
import java.net.URLEncoder

internal fun searchUrl(selection: String): String =
    "https://www.google.com/search?q=" + URLEncoder.encode(selection, "UTF-8")

internal fun isWebUrl(url: String): Boolean = runCatching {
    val uri = Uri.parse(url)
    (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrEmpty()
}.getOrDefault(false)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderSearch(
    selection: String,
    onBrowserCreated: (WebView) -> Unit = {},
    onBrowserDisposed: () -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var canBack by remember { mutableStateOf(false) }
    var canForward by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    fun openExternal(url: String) {
        if (!isWebUrl(url)) return
        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: ActivityNotFoundException) { }
        catch (_: SecurityException) { }
    }
    DisposableEffect(Unit) {
        onDispose {
            browser?.apply { stopLoading(); webChromeClient = null; webViewClient = WebViewClient(); destroy() }
            browser = null
            onBrowserDisposed()
        }
    }
    val goBackOrClose: () -> Unit = { if (browser?.canGoBack() == true) browser?.goBack() else onClose() }
    Dialog(onDismissRequest = goBackOrClose, properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        SideEffect { (view.parent as? DialogWindowProvider)?.window?.setDimAmount(0f) }
        BackHandler { if (browser?.canGoBack() == true) browser?.goBack() else onClose() }
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.10f))) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime))) {
                val sheetHeight by animateDpAsState(if (expanded) maxHeight else maxHeight * 0.75f, Motion.standard(Motion.Panel), label = "Browser sheet height")
                val corner by animateDpAsState(if (expanded) 0.dp else 28.dp, Motion.standard(Motion.Panel), label = "Browser sheet corner")
                Surface(Modifier.fillMaxWidth().height(sheetHeight).align(Alignment.BottomCenter),
                    shape = RoundedCornerShape(topStart = corner, topEnd = corner),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                Column(Modifier.fillMaxSize()) {
                    BrowserToolbar(expanded, canBack, canForward, onClose,
                        onBack = { browser?.goBack() }, onForward = { browser?.goForward() },
                        onRefresh = { error = false; browser?.reload() },
                        onExternal = { browser?.url?.let(::openExternal) }, onExpand = { expanded = !expanded })
                    if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                        val uri = request.url
                                        if (isWebUrl(uri.toString())) return false
                                        if (request.isForMainFrame && request.hasGesture() && uri.scheme in setOf("mailto", "tel")) {
                                            try { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                                            catch (_: ActivityNotFoundException) { }
                                            catch (_: SecurityException) { }
                                        }
                                        return true
                                    }
                                    override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                                        error = false
                                        canBack = view.canGoBack(); canForward = view.canGoForward()
                                    }
                                    override fun onPageFinished(view: WebView, url: String?) {
                                        canBack = view.canGoBack(); canForward = view.canGoForward()
                                    }
                                    override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                                        if (request.isForMainFrame) error = true
                                    }
                                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                                        if (request.isForMainFrame && response.statusCode >= 400) error = true
                                    }
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView, newProgress: Int) { progress = newProgress }
                                }
                                browser = this
                                onBrowserCreated(this)
                                loadUrl(searchUrl(selection))
                            }
                        })
                        if (error) Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.search_load_failed))
                                TextButton(onClick = { error = false; browser?.reload() }) { Text(stringResource(R.string.search_retry)) }
                            }
                        }
                    }
                }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BrowserToolbar(
    expanded: Boolean, canBack: Boolean, canForward: Boolean, onClose: () -> Unit,
    onBack: () -> Unit, onForward: () -> Unit, onRefresh: () -> Unit,
    onExternal: () -> Unit, onExpand: () -> Unit,
) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        SearchButton("×", stringResource(R.string.search_close), true, onClose)
        SearchButton("‹", stringResource(R.string.search_back), canBack, onBack)
        SearchButton("›", stringResource(R.string.search_forward), canForward, onForward)
        SearchButton("↻", stringResource(R.string.search_refresh), true, onRefresh)
        SearchButton("↗", stringResource(R.string.search_external), true, onExternal)
        SearchButton(if (expanded) "⌄" else "⌃", stringResource(if (expanded) R.string.search_collapse else R.string.search_expand), true, onExpand)
    }
}

@Composable
private fun SearchButton(symbol: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp).semantics { contentDescription = description }) {
        Text(symbol, style = MaterialTheme.typography.headlineSmall)
    }
}
