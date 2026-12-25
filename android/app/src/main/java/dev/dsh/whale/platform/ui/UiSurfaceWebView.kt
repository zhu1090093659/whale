package dev.dsh.whale.platform.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.dsh.whale.BuildConfig
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.string
import java.io.ByteArrayInputStream
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

private class SurfaceWebView(context: Context) : WebView(context) {
    var loadedDocument = ""
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun UiSurfaceWebView(
    surface: UiSurface,
    onEvent: (String, JsonElement?) -> Unit,
    onViolation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val eventState = rememberUpdatedState(onEvent)
    val violationState = rememberUpdatedState(onViolation)
    if (surface.html.toByteArray().size > UiSurfaceStore.DOCUMENT_BYTES) {
        LaunchedEffect(surface.key, surface.html) { violationState.value("refused an HTML document over 256 KiB") }
        return
    }
    AndroidView(
        modifier = modifier.fillMaxWidth().heightIn(min = (surface.suggestedHeight ?: 120.0).dp),
        factory = { context ->
            WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
            CookieManager.getInstance().setAcceptCookie(false)
            SurfaceWebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.databaseEnabled = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.setGeolocationEnabled(false)
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mediaPlaybackRequiresUserGesture = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.safeBrowsingEnabled = true
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                addJavascriptInterface(Channel(
                    { type, payload -> eventState.value(type, payload) },
                    { note -> violationState.value(note) },
                ), "dshui")
                webViewClient = Client { violationState.value(it) }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        request.deny()
                    }
                    override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                        callback?.invoke(origin, false, false)
                    }
                }
                load(surface, this)
            }
        },
        update = { view -> if (view.loadedDocument != documentKey(surface)) load(surface, view) },
        onRelease = { view ->
            view.stopLoading()
            view.removeJavascriptInterface("dshui")
            view.loadUrl("about:blank")
            view.clearHistory()
            view.clearCache(true)
            view.removeAllViews()
            view.destroy()
        },
    )
}

private fun load(surface: UiSurface, view: SurfaceWebView) {
    view.loadedDocument = documentKey(surface)
    view.loadDataWithBaseURL("https://dshui.invalid", hardening(surface.html), "text/html", "utf-8", null)
}

private fun documentKey(surface: UiSurface) = surface.key + ":" + surface.html.hashCode()
private val DOCTYPE = Regex("^\\s*<!doctype[^>]*>", RegexOption.IGNORE_CASE)

private fun hardening(html: String): String {
    val policy = """<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' https:; style-src 'unsafe-inline' https:; img-src https: data: blob:; font-src https: data:; media-src https: data: blob:; connect-src https: data: blob:; frame-src 'none'; child-src 'none'; object-src 'none'; worker-src 'none'; base-uri 'none'; form-action 'none'">"""
    val script = """<script>(function(){
        window.open=function(){return null;};
        window.WebSocket=function(){throw new Error('dshui: WebSocket is disabled');};
        window.webkit={messageHandlers:{dshui:{postMessage:function(value){dshui.postMessage(JSON.stringify(value));}}}};
        try{Object.defineProperty(navigator,'geolocation',{get:function(){return undefined;}});}catch(e){}
        var deny=function(){return Promise.reject(new Error('dshui: this page may not use that'));};
        try{navigator.clipboard.read=deny;navigator.clipboard.readText=deny;}catch(e){}
        try{navigator.mediaDevices.getUserMedia=deny;navigator.mediaDevices.getDisplayMedia=deny;}catch(e){}
    })();</script>"""
    val doctype = DOCTYPE.find(html)
    return if (doctype == null) policy + script + html else html.substring(0, doctype.range.last + 1) + policy + script + html.substring(doctype.range.last + 1)
}

private class Channel(
    private val onEvent: (String, JsonElement?) -> Unit,
    private val onViolation: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun postMessage(message: String) {
        if (message.toByteArray().size > UiSurfaceStore.PAYLOAD_BYTES + 4096) return refuse("message is too large")
        val root = runCatching { WireJson.parseToJsonElement(message) as? JsonObject }.getOrNull() ?: return refuse("message is not an object")
        if (root.keys.any { it != "type" && it != "payload" }) return refuse("message has fields outside {type,payload}")
        val type = root.string("type")?.takeIf { it.isNotBlank() } ?: return refuse("message has no type")
        val payload = root["payload"]?.takeUnless { it is JsonNull }
        if (payload != null && payload.toString().toByteArray().size > UiSurfaceStore.PAYLOAD_BYTES) return refuse("payload exceeds 8 KiB")
        main.post { onEvent(type, payload) }
    }

    private fun refuse(note: String) { main.post { onViolation(note) } }
}

private class Client(private val onViolation: (String) -> Unit) : WebViewClient() {
    private val main = Handler(Looper.getMainLooper())
    private fun violate(note: String) { main.post { onViolation(note) } }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        violate("refused a top-level navigation to ${request.url.scheme}")
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val scheme = request.url.scheme?.lowercase()
        val destination = request.requestHeaders.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value?.lowercase()
        if (!request.isForMainFrame && destination in setOf("iframe", "frame", "document")) {
            violate("refused a subframe document")
            return blockedResponse()
        }
        if (scheme in setOf("https", "data", "blob", "about")) return null
        violate("refused a $scheme subresource")
        return blockedResponse()
    }

    private fun blockedResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
