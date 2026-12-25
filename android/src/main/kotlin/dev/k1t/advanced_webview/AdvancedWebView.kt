package dev.k1t.advanced_webview

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Message
import android.os.Parcel
import android.print.PdfExporter
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.flutter.Log
import io.flutter.plugin.platform.PlatformView
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/** One native WebView plus the clients that forward its callbacks to Dart. */
class AdvancedWebView(
    context: Context,
    params: CreationParamsMessage,
    private val flutterApi: AdvancedWebViewFlutterApi,
    private val scope: CoroutineScope,
    private val fileChooser: FileChooser,
    private val permissionRequester: PermissionRequester,
) : PlatformView {
    val id: Long = params.webViewId

    // Created before a platform view exists; the real (Activity) context is
    // swapped in by [attachToContext] so dialogs and IME work correctly.
    private val contextWrapper = MutableContextWrapper(context)
    val webView: WebView = WebView(contextWrapper)

    // The view Flutter shows: the WebView inside a pull-to-refresh container.
    // Pull-to-refresh is off by default, so the container only passes touches through.
    val container: SwipeRefreshLayout = SwipeRefreshLayout(contextWrapper).apply {
        addView(webView)
        isEnabled = false
        setOnRefreshListener { webView.reload() }
    }

    private val assetLoader = WebViewAssetLoader.Builder()
        .setDomain(ASSET_DOMAIN)
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context.applicationContext))
        .build()

    private val hasNavigationDelegate = params.hasNavigationDelegate
    private val hasNewWindowDelegate = params.hasNewWindowDelegate
    private val hasPermissionDelegate = params.hasPermissionDelegate
    private val hasSslErrorDelegate = params.hasSslErrorDelegate
    private val hasHttpAuthDelegate = params.hasHttpAuthDelegate
    private val hasClientCertDelegate = params.hasClientCertDelegate
    private val hasConsoleMessageDelegate = params.hasConsoleMessageDelegate
    private val hasJsDialogDelegate = params.hasJsDialogDelegate
    private val hasHttpErrorDelegate = params.hasHttpErrorDelegate
    private val hasFindDelegate = params.hasFindDelegate
    private val hasFaviconDelegate = params.hasFaviconDelegate
    private val hasFullscreenDelegate = params.hasFullscreenDelegate
    private val hasUrlChangedDelegate = params.hasUrlChangedDelegate
    private var fullscreen: Fullscreen? = null
    private val interceptSchemes = params.interceptSchemes.map { it.lowercase(Locale.ROOT) }.toSet()
    private val scriptHandlers = mutableListOf<ScriptHandler>()

    /** Read on WebView's IO threads in `shouldInterceptRequest`, so it is replaced as a whole. */
    @Volatile private var blockRules: List<BlockRule> = emptyList()
    private var hideScriptHandler: ScriptHandler? = null
    private var isDestroyed = false

    /** Called after a page started or finished loading or its title changed, e.g. to refresh a toolbar. */
    var onPageStateChanged: (() -> Unit)? = null

    /** How long a WebView IO thread waits for Dart to answer an intercepted request. Tests shorten it. */
    internal var interceptTimeoutMillis = INTERCEPT_TIMEOUT_MILLIS
    private var findQuery: String? = null
    private var pendingFind: CancellableContinuation<FindResultMessage>? = null

    init {
        // Without a delegate, window.open and target=_blank load in this WebView.
        webView.settings.setSupportMultipleWindows(hasNewWindowDelegate)
        applySettings(params.settings)
        webView.webViewClient = Client()
        webView.webChromeClient = ChromeClient()
        params.javaScriptChannelNames.forEach(::addJavaScriptChannel)
        params.userScripts.forEach(::addUserScript)
        if (params.hasDownloadDelegate) webView.setDownloadListener(::onDownload)
        if (params.hasLongPressDelegate) installLongPress()
        if (hasFindDelegate) webView.setFindListener(::onFindResult)
        if (params.hasScrollDelegate) {
            webView.setOnScrollChangeListener { _, x, y, _, _ ->
                send { flutterApi.onScrollChanged(id, x / density, y / density) }
            }
        }
        if (params.javaScriptHandlerNames.isNotEmpty()) installHandlerBridge(params.javaScriptHandlerObjectName)
    }

    // The long-click callback has no position, so remember where the last touch went down.
    @SuppressLint("ClickableViewAccessibility")
    private fun installLongPress() {
        var downX = 0f
        var downY = 0f
        webView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
            }
            false
        }
        // Returning false keeps the platform behaviour (text selection, context menu).
        webView.setOnLongClickListener {
            send { flutterApi.onLongPress(id, downX / density, downY / density) }
            false
        }
    }

    private fun onDownload(
        url: String,
        @Suppress("UNUSED_PARAMETER") userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long,
    ) {
        val request = DownloadRequestMessage(
            url = url,
            suggestedFilename = URLUtil.guessFileName(url, contentDisposition, mimeType),
            mimeType = mimeType?.takeIf { it.isNotEmpty() },
            contentLength = contentLength.takeIf { it > 0 },
        )
        send { flutterApi.onDownloadStart(id, request) }
    }

    fun attachToContext(context: Context) {
        contextWrapper.baseContext = context
        // A re-created platform view reuses this WebView; detach it from the
        // previous container so it can be added to the new one.
        (container.parent as? ViewGroup)?.removeView(container)
    }

    // Dialogs started by the page (file picker, permission prompts) must appear over the Activity the
    // WebView is shown in. The in-app browser is a separate Activity that covers the Flutter one.
    private fun browserActivity(): InAppBrowserActivity? {
        var current: Context? = contextWrapper.baseContext
        while (current is ContextWrapper && current !is Activity) current = current.baseContext
        return current as? InAppBrowserActivity
    }

    /** Result of a file picker started from the in-app browser Activity. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean =
        fileChooser.onActivityResult(requestCode, resultCode, data)

    /** Result of a permission dialog shown over the in-app browser Activity. */
    fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean =
        permissionRequester.onRequestPermissionsResult(requestCode, permissions, grantResults)

    /** Answers pending page dialogs that [host] showed, because it is going away. */
    fun releaseHost(host: Activity) {
        fileChooser.release(host)
        permissionRequester.release(host)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun applySettings(settings: WebViewSettingsMessage) {
        with(webView.settings) {
            javaScriptEnabled = settings.javaScriptEnabled
            mediaPlaybackRequiresUserGesture = settings.mediaPlaybackRequiresUserGesture
            setSupportZoom(settings.supportZoom)
            builtInZoomControls = settings.builtInZoomControls
            displayZoomControls = settings.displayZoomControls
            javaScriptCanOpenWindowsAutomatically = settings.javaScriptCanOpenWindowsAutomatically
            textZoom = settings.textZoom.toInt()
            cacheMode = when (settings.cacheMode) {
                CacheModeMessage.NORMAL -> WebSettings.LOAD_DEFAULT
                CacheModeMessage.PREFER_CACHE -> WebSettings.LOAD_CACHE_ELSE_NETWORK
                CacheModeMessage.CACHE_ONLY -> WebSettings.LOAD_CACHE_ONLY
                CacheModeMessage.NO_CACHE -> WebSettings.LOAD_NO_CACHE
            }
            domStorageEnabled = settings.domStorageEnabled
            allowFileAccess = settings.allowFileAccess
            allowContentAccess = settings.allowContentAccess
            mixedContentMode = when (settings.mixedContentMode) {
                MixedContentModeMessage.NEVER_ALLOW -> WebSettings.MIXED_CONTENT_NEVER_ALLOW
                MixedContentModeMessage.COMPATIBILITY -> WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                MixedContentModeMessage.ALWAYS_ALLOW -> WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            setGeolocationEnabled(settings.geolocationEnabled)
            // API 33+ has it in the framework; older WebViews may lack it, then the setting stays off.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isAlgorithmicDarkeningAllowed = settings.algorithmicDarkeningAllowed
            } else if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, settings.algorithmicDarkeningAllowed)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = settings.safeBrowsingEnabled
            }
            minimumFontSize = settings.minimumFontSize?.toInt() ?: DEFAULT_MINIMUM_FONT_SIZE
            userAgentString = settings.userAgent ?: WebSettings.getDefaultUserAgent(webView.context)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, settings.thirdPartyCookiesEnabled)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            WebSettingsCompat.setWebAuthenticationSupport(
                webView.settings,
                if (settings.passkeysEnabled) {
                    WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_APP
                } else {
                    WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE
                },
            )
        }
        webView.setVerticalScrollBarEnabled(settings.scrollbarsVisible)
        webView.setHorizontalScrollBarEnabled(settings.scrollbarsVisible)
        webView.overScrollMode =
            if (settings.overScrollEnabled) View.OVER_SCROLL_IF_CONTENT_SCROLLS else View.OVER_SCROLL_NEVER
        WebView.setWebContentsDebuggingEnabled(settings.inspectable)
        container.isEnabled = settings.pullToRefreshEnabled
        if (!settings.pullToRefreshEnabled) container.isRefreshing = false
        webView.setBackgroundColor(
            settings.backgroundColor?.toInt()
                ?: if (settings.transparentBackground) Color.TRANSPARENT else Color.WHITE,
        )
    }

    /** Back/forward list and scroll position as a marshalled [Bundle], or null while the list is empty. */
    fun saveState(): ByteArray? {
        val bundle = Bundle()
        if (webView.saveState(bundle) == null) return null
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    fun restoreState(state: ByteArray): Boolean {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(state, 0, state.size)
            parcel.setDataPosition(0)
            val bundle = parcel.readBundle(AdvancedWebView::class.java.classLoader)
            bundle != null && webView.restoreState(bundle) != null
        } catch (e: RuntimeException) {
            // A snapshot from another version can fail to parse.
            false
        } finally {
            parcel.recycle()
        }
    }

    /** Opens the system print dialog; needs the Activity the platform view is shown in. */
    fun printPage(jobName: String?) {
        var current: Context? = webView.context
        while (current is ContextWrapper && current !is Activity) current = current.baseContext
        val activity = current as? Activity ?: throw FlutterError("not-attached", "The WebView is not shown", null)
        val name = jobName ?: webView.title ?: "Document"
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
        printManager.print(name, webView.createPrintDocumentAdapter(name), PrintAttributes.Builder().build())
    }

    /**
     * Renders the page to A4 PDF pages through the print framework, via a temporary file because
     * [android.print.PrintDocumentAdapter] only writes to file descriptors.
     */
    suspend fun createPdf(): ByteArray = suspendCancellableCoroutine { cont ->
        val file = File.createTempFile("advanced_webview_", ".pdf", webView.context.cacheDir)
        try {
            val adapter = webView.createPrintDocumentAdapter("document")
            PdfExporter.export(adapter, file) { error ->
                val result = if (error == null) runCatching { file.readBytes() } else Result.failure(error)
                file.delete()
                result.fold(
                    { if (cont.isActive) cont.resume(it) },
                    {
                        if (cont.isActive) cont.resumeWithException(FlutterError("pdf-failed", it.message, null))
                    },
                )
            }
        } catch (e: Exception) {
            file.delete()
            if (cont.isActive) cont.resumeWithException(FlutterError("pdf-failed", e.message, null))
        }
        cont.invokeOnCancellation { file.delete() }
    }

    private val density: Double get() = webView.resources.displayMetrics.density.toDouble()

    /** Scroll offsets are logical pixels, like Flutter and iOS. */
    fun scrollTo(x: Double, y: Double) = webView.scrollTo((x * density).roundToInt(), (y * density).roundToInt())

    fun scrollBy(dx: Double, dy: Double) = webView.scrollBy((dx * density).roundToInt(), (dy * density).roundToInt())

    /** The zoom scale in logical pixels per CSS pixel, like iOS. */
    @Suppress("DEPRECATION")
    fun zoomScale(): Double = webView.scale / density

    /** `WebView.zoomBy` accepts factors from 0.01 to 100 only and throws otherwise. */
    fun zoomBy(factor: Double) = webView.zoomBy(factor.toFloat().coerceIn(MIN_ZOOM_FACTOR, MAX_ZOOM_FACTOR))

    fun setZoomScale(scale: Double) {
        val current = zoomScale()
        if (current > 0) zoomBy(scale / current)
    }

    fun scrollPosition(): ScrollPositionMessage = ScrollPositionMessage(
        webView.scrollX / density,
        webView.scrollY / density,
    )

    /** PNG of the visible area, or null while the view has no size. */
    fun takeScreenshot(): ByteArray? {
        if (webView.width <= 0 || webView.height <= 0) return null
        val bitmap = Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
        return try {
            webView.draw(Canvas(bitmap))
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * A new query starts a search ([WebView.findAllAsync]); repeating it moves
     * to the next or previous match ([WebView.findNext]). Completes when the
     * WebView has finished counting. A search started while another is pending
     * completes the earlier one as "not found".
     */
    suspend fun find(query: String, forward: Boolean): FindResultMessage {
        if (query.isEmpty()) {
            clearMatches()
            return FindResultMessage(found = false, matchCount = 0)
        }
        return suspendCancellableCoroutine { cont ->
            pendingFind?.resume(FindResultMessage(found = false))
            pendingFind = cont
            cont.invokeOnCancellation { if (pendingFind === cont) pendingFind = null }
            webView.setFindListener(::onFindResult)
            if (query == findQuery) {
                webView.findNext(forward)
            } else {
                findQuery = query
                webView.findAllAsync(query)
            }
        }
    }

    internal fun onFindResult(activeMatchOrdinal: Int, numberOfMatches: Int, isDoneCounting: Boolean) {
        if (hasFindDelegate) {
            send {
                flutterApi.onFindResult(id, activeMatchOrdinal.toLong(), numberOfMatches.toLong(), isDoneCounting)
            }
        }
        if (!isDoneCounting) return
        val cont = pendingFind ?: return
        pendingFind = null
        cont.resume(
            FindResultMessage(
                found = numberOfMatches > 0,
                matchCount = numberOfMatches.toLong(),
                activeMatchIndex = if (numberOfMatches > 0) activeMatchOrdinal.toLong() else null,
            ),
        )
    }

    fun clearMatches() {
        findQuery = null
        pendingFind?.resume(FindResultMessage(found = false))
        pendingFind = null
        webView.clearMatches()
    }

    suspend fun evaluateJavaScript(source: String): String? = suspendCancellableCoroutine { cont ->
        webView.evaluateJavascript(source) { result ->
            // Android already returns JSON; "null" covers both null and undefined.
            cont.resume(if (result == null || result == "null") null else result)
        }
    }

    fun addUserScript(script: UserScriptMessage) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            "User scripts need a WebView that supports DOCUMENT_START_SCRIPT"
        }
        scriptHandlers += WebViewCompat.addDocumentStartJavaScript(webView, script.wrapped(), setOf("*"))
    }

    private class BlockRule(val pattern: Pattern, val types: Set<ContentBlockerResourceTypeMessage>)

    fun setContentBlockers(rules: List<ContentBlockerRuleMessage>) {
        val blocking = mutableListOf<BlockRule>()
        val hiding = JSONArray()
        for (rule in rules) {
            val pattern = try {
                Pattern.compile(rule.urlFilter, Pattern.CASE_INSENSITIVE)
            } catch (e: PatternSyntaxException) {
                throw FlutterError("invalid-argument", "Invalid urlFilter '${rule.urlFilter}': ${e.description}", null)
            }
            when (rule.action) {
                ContentBlockerActionMessage.BLOCK -> blocking += BlockRule(pattern, rule.resourceTypes.toSet())

                ContentBlockerActionMessage.CSS_DISPLAY_NONE -> {
                    val selector = rule.selector?.trim().orEmpty()
                    if (selector.isEmpty()) throw FlutterError("invalid-argument", "A selector is required", null)
                    hiding.put(JSONObject().put("url", rule.urlFilter).put("selector", selector))
                }
            }
        }
        if (hiding.length() > 0) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                throw FlutterError("unsupported", "Hiding elements needs DOCUMENT_START_SCRIPT support", null)
            }
        }
        blockRules = blocking
        hideScriptHandler?.remove()
        hideScriptHandler = if (hiding.length() > 0) {
            WebViewCompat.addDocumentStartJavaScript(webView, hideScript(hiding), setOf("*"))
        } else {
            null
        }
    }

    /** One `<style>` rule per selector, so a selector the browser rejects cannot break the others. */
    private fun hideScript(rules: JSONArray): String = """
        (function() {
          var rules = $rules;
          var css = '';
          for (var i = 0; i < rules.length; i++) {
            var matches = false;
            try { matches = new RegExp(rules[i].url, 'i').test(location.href); } catch (e) {}
            if (matches) css += rules[i].selector + ' { display: none !important; }\n';
          }
          if (!css) return;
          var style = document.createElement('style');
          style.textContent = css;
          (document.head || document.documentElement).appendChild(style);
        })();
    """.trimIndent()

    private fun blockedResponse(request: WebResourceRequest): WebResourceResponse? {
        val rules = blockRules
        if (rules.isEmpty()) return null
        val url = request.url.toString()
        val type = request.resourceType()
        val blocked = rules.any { rule ->
            (rule.types.isEmpty() || type in rule.types) && rule.pattern.matcher(url).find()
        }
        return if (blocked) WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0))) else null
    }

    /** WebView does not report the resource type, so it is read from the request. */
    private fun WebResourceRequest.resourceType(): ContentBlockerResourceTypeMessage {
        if (isForMainFrame) return ContentBlockerResourceTypeMessage.DOCUMENT
        val extension = url.lastPathSegment?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        val accept = requestHeaders.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase(Locale.ROOT).orEmpty()
        return when {
            extension in setOf("js", "mjs") -> ContentBlockerResourceTypeMessage.SCRIPT

            extension == "css" || accept.startsWith("text/css") -> ContentBlockerResourceTypeMessage.STYLESHEET

            extension in setOf("woff", "woff2", "ttf", "otf", "eot") -> ContentBlockerResourceTypeMessage.FONT

            extension in setOf("mp4", "webm", "ogg", "mp3", "m4a", "wav", "m3u8", "mpd") ->
                ContentBlockerResourceTypeMessage.MEDIA

            extension in setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp") ||
                accept.startsWith("image/") -> ContentBlockerResourceTypeMessage.IMAGE

            accept.startsWith("text/html") -> ContentBlockerResourceTypeMessage.DOCUMENT

            else -> ContentBlockerResourceTypeMessage.OTHER
        }
    }

    fun removeAllUserScripts() {
        scriptHandlers.forEach { it.remove() }
        scriptHandlers.clear()
    }

    /**
     * Document-start scripts run in every frame, so a main-frame-only script
     * checks `window.top`, and an at-document-end script waits for the DOM.
     */
    private fun UserScriptMessage.wrapped(): String {
        val frameGuard = if (mainFrameOnly) "if (window.top !== window) return;" else ""
        val schedule = if (injectionTime == UserScriptInjectionTimeMessage.AT_DOCUMENT_END) {
            "if (document.readyState === 'loading') " +
                "document.addEventListener('DOMContentLoaded', run); else run();"
        } else {
            "run();"
        }
        return "(function() { $frameGuard function run() {\n$source\n} $schedule })();"
    }

    suspend fun setCookie(cookie: CookieMessage) {
        val scheme = if (cookie.isSecure) "https" else "http"
        val url = "$scheme://${cookie.domain.trimStart('.')}${cookie.path}"
        val stored = suspendCancellableCoroutine { cont ->
            CookieManager.getInstance().setCookie(url, cookie.toSetCookieHeader()) { cont.resume(it) }
        }
        check(stored) { "The cookie '${cookie.name}' was rejected for $url" }
        CookieManager.getInstance().flush()
    }

    /** Android only exposes `name=value` pairs, so the other attributes are defaults. */
    fun getCookies(url: String): List<CookieMessage> {
        val host = Uri.parse(url).host.orEmpty()
        val header = CookieManager.getInstance().getCookie(url) ?: return emptyList()
        return header.split(";").mapNotNull { pair ->
            val separator = pair.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            CookieMessage(
                name = pair.substring(0, separator).trim(),
                value = pair.substring(separator + 1).trim(),
                domain = host,
                path = "/",
                isSecure = false,
                isHttpOnly = false,
            )
        }
    }

    /**
     * Android cannot clear localStorage and IndexedDB separately: either one clears all DOM storage
     * of the app, like [WebStorage.deleteAllData].
     */
    fun clearWebsiteData(types: List<WebsiteDataTypeMessage>) {
        if (WebsiteDataTypeMessage.CACHE in types) webView.clearCache(true)
        if (WebsiteDataTypeMessage.LOCAL_STORAGE in types || WebsiteDataTypeMessage.INDEXED_DB in types) {
            WebStorage.getInstance().deleteAllData()
        }
    }

    /** Expires the cookies [names] of [url]; Android cannot see their domain or path, so it tries the likely ones. */
    suspend fun deleteCookies(url: String, names: List<String>) {
        val uri = Uri.parse(url)
        val host = uri.host.orEmpty()
        val scheme = uri.scheme ?: "https"
        val segments = uri.pathSegments
        val paths = listOf("/") + segments.indices.map { "/" + segments.take(it + 1).joinToString("/") }
        // The host itself, then each parent domain that still has two labels (never a bare top-level domain).
        val labels = host.split('.')
        val domains = (0 until labels.size - 1).map { labels.drop(it).joinToString(".") }
        val manager = CookieManager.getInstance()
        for (name in names) {
            for (path in paths) {
                val base = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path"
                suspendCancellableCoroutine<Boolean> { cont ->
                    manager.setCookie("$scheme://$host$path", base) { cont.resume(it) }
                }
                for (domain in domains) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        manager.setCookie("$scheme://$host$path", "$base; Domain=$domain") { cont.resume(it) }
                    }
                }
            }
        }
        manager.flush()
    }

    suspend fun deleteCookie(url: String, name: String) = deleteCookies(url, listOf(name))

    suspend fun deleteCookies(url: String) = deleteCookies(url, getCookies(url).map { it.name })

    suspend fun clearCookies() {
        suspendCancellableCoroutine<Boolean> { cont ->
            CookieManager.getInstance().removeAllCookies { cont.resume(it) }
        }
        CookieManager.getInstance().flush()
    }

    @SuppressLint("JavascriptInterface", "AddJavascriptInterface")
    private fun addJavaScriptChannel(name: String) {
        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun postMessage(message: String) {
                    // Called on a JavaBridge thread; scope dispatches to main.
                    send { flutterApi.onJavaScriptMessage(id, name, message) }
                }
            },
            name,
        )
    }

    /**
     * Exposes `window.<objectName>.callHandler(name, ...args)`. Requests travel over a
     * `WebMessageListener` (which replies to the frame that asked), and a document-start
     * shim turns them into promises. The shim is not tracked in [scriptHandlers], so
     * [removeAllUserScripts] leaves it alone.
     */
    private fun installHandlerBridge(objectName: String) {
        check(
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT),
        ) {
            "JavaScript handlers need a WebView that supports WEB_MESSAGE_LISTENER and DOCUMENT_START_SCRIPT"
        }
        WebViewCompat.addWebMessageListener(webView, BRIDGE_NAME, setOf("*")) { _, message, _, _, replyProxy ->
            handleHandlerCall(message.data, replyProxy)
        }
        WebViewCompat.addDocumentStartJavaScript(webView, handlerShim(objectName), setOf("*"))
    }

    private fun handleHandlerCall(data: String?, replyProxy: JavaScriptReplyProxy) {
        val request = try {
            JSONObject(data ?: return)
        } catch (e: JSONException) {
            return
        }
        val callId = request.optString("id")
        scope.launch {
            val response = JSONObject().put("id", callId)
            try {
                val value = flutterApi.onJavaScriptHandlerCall(
                    id,
                    request.getString("name"),
                    request.getString("args"),
                )
                response.put("ok", true).put("value", value)
            } catch (e: Throwable) {
                response.put("ok", false).put("error", e.message ?: e.toString())
            }
            if (isDestroyed) return@launch
            try {
                replyProxy.postMessage(response.toString())
            } catch (e: Throwable) {
                // The frame went away (navigation) before the answer was ready.
                Log.w(TAG, "Failed to reply to a JavaScript handler call: ${e.message}")
            }
        }
    }

    override fun getView(): View = container

    override fun dispose() {
        // Lifetime is owned by Dart (AdvancedWebViewHostApi.dispose), not by the
        // platform view, so the WebView survives re-attachment.
    }

    /** Reads the favicon URL from the page's markup, the same way on both platforms. */
    private fun reportFavicon() {
        webView.evaluateJavascript(FAVICON_SCRIPT) { result ->
            // The result is a JSON string, or "null".
            val url = if (result == null || result == "null") null else JSONArray("[$result]").getString(0)
            send { flutterApi.onFaviconChanged(id, url) }
        }
    }

    /** What the page is showing fullscreen, and how to put the Activity back. */
    private class Fullscreen(
        val host: FrameLayout,
        val callback: WebChromeClient.CustomViewCallback,
        val activity: Activity,
        val previousFlags: Int,
        val backCallback: Any?,
    )

    /**
     * Covers the Activity with the view the page wants fullscreen (WebView's video or element fullscreen).
     * Without an Activity there is nowhere to show it, so the request is refused.
     */
    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        var current: Context? = contextWrapper.baseContext
        while (current is ContextWrapper && current !is Activity) current = current.baseContext
        val activity = current as? Activity
        if (activity == null || fullscreen != null) {
            callback.onCustomViewHidden()
            return
        }
        val host = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            isFocusableInTouchMode = true
            // Back leaves fullscreen. Key events cover older Android; newer ones route back through a dispatcher.
            setOnKeyListener { _, keyCode, event ->
                (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP).also {
                    if (it) exitFullscreen()
                }
            }
        }
        val decor = activity.window.decorView as ViewGroup
        decor.addView(host, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        host.requestFocus()
        @Suppress("DEPRECATION")
        val previousFlags = decor.systemUiVisibility
        @Suppress("DEPRECATION")
        decor.systemUiVisibility = FULLSCREEN_FLAGS
        val backCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OnBackInvokedCallback { exitFullscreen() }.also {
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    it,
                )
            }
        } else {
            null
        }
        fullscreen = Fullscreen(host, callback, activity, previousFlags, backCallback)
        if (hasFullscreenDelegate) send { flutterApi.onEnterFullscreen(id) }
    }

    private fun exitFullscreen() {
        val state = fullscreen ?: return
        fullscreen = null
        val decor = state.activity.window.decorView as ViewGroup
        decor.removeView(state.host)
        state.host.removeAllViews()
        @Suppress("DEPRECATION")
        decor.systemUiVisibility = state.previousFlags
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (state.backCallback as? OnBackInvokedCallback)?.let {
                state.activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
        }
        state.callback.onCustomViewHidden()
        if (hasFullscreenDelegate) send { flutterApi.onExitFullscreen(id) }
    }

    fun destroy() {
        if (isDestroyed) return
        exitFullscreen()
        isDestroyed = true
        webView.stopLoading()
        webView.destroy()
    }

    /**
     * Asks Dart to answer [request] when its scheme was registered. WebView calls this on an IO thread and
     * needs the answer synchronously, so that thread waits while the main thread talks to Dart. A failure or a
     * timeout lets the request through.
     */
    private fun interceptRequest(request: WebResourceRequest): WebResourceResponse? {
        val scheme = request.url.scheme?.lowercase(Locale.ROOT)
        if (scheme == null || scheme !in interceptSchemes) return null
        // Waiting on the main thread would deadlock, because the answer is delivered there.
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val message = InterceptRequestMessage(
            url = request.url.toString(),
            method = request.method,
            headers = request.requestHeaders.orEmpty(),
            isMainFrame = request.isForMainFrame,
        )
        val answer = CompletableFuture<InterceptResponseMessage?>()
        scope.launch {
            val response = try {
                if (isDestroyed) null else flutterApi.onInterceptRequest(id, message)
            } catch (e: Throwable) {
                Log.w(TAG, "Intercept delegate failed, letting the request through: ${e.message}")
                null
            }
            answer.complete(response)
        }
        val response = try {
            answer.get(interceptTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "No answer for ${message.url}, letting the request through: ${e.javaClass.simpleName}")
            null
        } ?: return null
        return response.toWebResourceResponse()
    }

    /** Fire-and-forget call into Dart. Failures are logged, never thrown. */
    private fun send(block: suspend () -> Unit) {
        scope.launch {
            if (isDestroyed) return@launch
            try {
                block()
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to deliver event to Dart: ${e.message}")
            }
        }
    }

    private inner class Client : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            send { flutterApi.onPageStarted(id, url) }
            onPageStateChanged?.invoke()
        }

        override fun onPageFinished(view: WebView, url: String) {
            container.isRefreshing = false
            if (hasFaviconDelegate) reportFavicon()
            send { flutterApi.onPageFinished(id, url) }
            onPageStateChanged?.invoke()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (hasUrlChangedDelegate && !isReload) send { flutterApi.onUrlChanged(id, url) }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            container.isRefreshing = false
            val message = WebResourceErrorMessage(
                errorCode = error.errorCode.toLong(),
                message = error.description.toString(),
                isMainFrame = request.isForMainFrame,
                url = request.url.toString(),
            )
            send { flutterApi.onReceivedError(id, message) }
        }

        // Serves Flutter assets loaded with `loadFlutterAsset` and the schemes Dart asked for; every other
        // request goes to the network.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            blockedResponse(request) ?: assetLoader.shouldInterceptRequest(request.url) ?: interceptRequest(request)

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (!hasHttpErrorDelegate) return
            val message = HttpErrorMessage(
                url = request.url.toString(),
                statusCode = errorResponse.statusCode.toLong(),
                isMainFrame = request.isForMainFrame,
            )
            send { flutterApi.onReceivedHttpError(id, message) }
        }

        // Returning false would terminate the whole app; the dead WebView is left for Dart to dispose and recreate.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            send { flutterApi.onRenderProcessGone(id, RenderProcessGoneMessage(didCrash = detail.didCrash())) }
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            if (!hasSslErrorDelegate) {
                handler.cancel()
                return
            }
            val url = error.url.orEmpty()
            val message = SslErrorMessage(url, Uri.parse(url).host.orEmpty(), error.describe())
            scope.launch {
                val decision = try {
                    flutterApi.onSslError(id, message)
                } catch (e: Throwable) {
                    Log.w(TAG, "SSL error delegate failed, refusing the load: ${e.message}")
                    SslErrorDecisionMessage.CANCEL
                }
                if (decision == SslErrorDecisionMessage.PROCEED && !isDestroyed) handler.proceed() else handler.cancel()
            }
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String?) {
            if (!hasHttpAuthDelegate) {
                handler.cancel()
                return
            }
            val request = HttpAuthRequestMessage(host, realm?.takeIf { it.isNotEmpty() })
            scope.launch {
                val credentials = try {
                    flutterApi.onHttpAuthRequest(id, request)
                } catch (e: Throwable) {
                    Log.w(TAG, "HTTP auth delegate failed, cancelling: ${e.message}")
                    null
                }
                if (credentials != null && !isDestroyed) {
                    handler.proceed(credentials.username, credentials.password)
                } else {
                    handler.cancel()
                }
            }
        }

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
            if (!hasClientCertDelegate) {
                request.cancel()
                return
            }
            val message = ClientCertRequestMessage(request.host, request.port.toLong(), null)
            scope.launch {
                val response = try {
                    flutterApi.onClientCertRequest(id, message)
                } catch (e: Throwable) {
                    Log.w(TAG, "Client certificate delegate failed, cancelling: ${e.message}")
                    null
                }
                if (isDestroyed) return@launch
                when (response?.action) {
                    ClientCertActionMessage.PROCEED -> proceedWithIdentity(request, response)
                    ClientCertActionMessage.IGNORE -> request.ignore()
                    else -> request.cancel()
                }
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Android needs a synchronous answer. For main-frame navigations we
            // cancel, ask Dart, and re-issue the load if allowed. Sub-frame
            // navigations cannot be re-issued, so they are always allowed.
            if (!hasNavigationDelegate || !request.isForMainFrame) return false
            val url = request.url.toString()
            scope.launch {
                val decision = try {
                    flutterApi.shouldOverrideUrlLoading(id, NavigationRequestMessage(url, true))
                } catch (e: Throwable) {
                    Log.w(TAG, "Navigation delegate failed, allowing navigation: ${e.message}")
                    NavigationDecisionMessage.NAVIGATE
                }
                if (decision == NavigationDecisionMessage.NAVIGATE && !isDestroyed) {
                    webView.loadUrl(url)
                }
            }
            return true
        }
    }

    /** Asks Dart whether a page may use [resources]. Errors count as a denial. */
    private fun askDart(origin: String, resources: List<PermissionResourceMessage>, onDecision: (Boolean) -> Unit) {
        scope.launch {
            val allowed = try {
                flutterApi.onPermissionRequest(id, PermissionRequestMessage(origin, resources)) ==
                    PermissionDecisionMessage.GRANT
            } catch (e: Throwable) {
                Log.w(TAG, "Permission delegate failed, denying: ${e.message}")
                false
            }
            if (!isDestroyed) onDecision(allowed)
        }
    }

    /**
     * Asks Dart to answer a JavaScript dialog. Errors count as a dismissal, so the page is never left
     * blocked.
     */
    private fun askJsDialog(
        type: JsDialogTypeMessage,
        url: String,
        message: String,
        defaultText: String?,
        onAnswer: (JsDialogResultMessage) -> Unit,
    ) {
        scope.launch {
            val answer = try {
                flutterApi.onJsDialog(id, JsDialogRequestMessage(type, message, url, defaultText))
            } catch (e: Throwable) {
                Log.w(TAG, "JavaScript dialog delegate failed, dismissing: ${e.message}")
                JsDialogResultMessage(accepted = false)
            }
            if (!isDestroyed) onAnswer(answer)
        }
    }

    private inner class ChromeClient : WebChromeClient() {
        // Returning false shows the platform's default dialog.
        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (!hasJsDialogDelegate) return false
            askJsDialog(JsDialogTypeMessage.ALERT, url, message, null) { result.confirm() }
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (!hasJsDialogDelegate) return false
            askJsDialog(JsDialogTypeMessage.CONFIRM, url, message, null) {
                if (it.accepted) result.confirm() else result.cancel()
            }
            return true
        }

        override fun onJsPrompt(
            view: WebView,
            url: String,
            message: String,
            defaultValue: String?,
            result: JsPromptResult,
        ): Boolean {
            if (!hasJsDialogDelegate) return false
            askJsDialog(JsDialogTypeMessage.PROMPT, url, message, defaultValue) {
                if (it.accepted) result.confirm(it.text ?: defaultValue.orEmpty()) else result.cancel()
            }
            return true
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) = enterFullscreen(view, callback)

        override fun onHideCustomView() = exitFullscreen()

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            send { flutterApi.onProgressChanged(id, newProgress.toLong()) }
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            send { flutterApi.onTitleChanged(id, title) }
            onPageStateChanged?.invoke()
        }

        // Returning false keeps the platform logging (Logcat).
        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (!hasConsoleMessageDelegate) return false
            val message = ConsoleMessageMessage(
                level = when (consoleMessage.messageLevel()) {
                    ConsoleMessage.MessageLevel.DEBUG -> ConsoleMessageLevelMessage.DEBUG
                    ConsoleMessage.MessageLevel.TIP -> ConsoleMessageLevelMessage.INFO
                    ConsoleMessage.MessageLevel.WARNING -> ConsoleMessageLevelMessage.WARNING
                    ConsoleMessage.MessageLevel.ERROR -> ConsoleMessageLevelMessage.ERROR
                    else -> ConsoleMessageLevelMessage.LOG
                },
                message = consoleMessage.message(),
                sourceUrl = consoleMessage.sourceId()?.takeIf { it.isNotEmpty() },
                lineNumber = consoleMessage.lineNumber().toLong(),
            )
            send { flutterApi.onConsoleMessage(id, message) }
            return false
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean = fileChooser.show(filePathCallback, fileChooserParams, browserActivity())

        override fun onPermissionRequest(request: PermissionRequest) {
            // Resources without a Dart equivalent (protected media, MIDI) are never granted.
            val mapped = request.resources.mapNotNull { resource ->
                when (resource) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                        Triple(resource, PermissionResourceMessage.CAMERA, Manifest.permission.CAMERA)

                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        Triple(resource, PermissionResourceMessage.MICROPHONE, Manifest.permission.RECORD_AUDIO)

                    else -> null
                }
            }
            if (!hasPermissionDelegate || mapped.isEmpty() || mapped.size != request.resources.size) {
                request.deny()
                return
            }
            askDart(request.origin.toString(), mapped.map { it.second }) { allowed ->
                if (!allowed) {
                    request.deny()
                    return@askDart
                }
                // The page may only use what the user also allowed the app to use.
                permissionRequester.request(mapped.map { it.third }, browserActivity()) { held ->
                    val granted = mapped.filter { it.third in held }.map { it.first }
                    if (granted.size == mapped.size) request.grant(granted.toTypedArray()) else request.deny()
                }
            }
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            if (!hasPermissionDelegate) {
                callback.invoke(origin, false, false)
                return
            }
            askDart(origin, listOf(PermissionResourceMessage.GEOLOCATION)) { allowed ->
                if (!allowed) {
                    callback.invoke(origin, false, false)
                    return@askDart
                }
                permissionRequester.request(
                    listOf(Manifest.permission.ACCESS_FINE_LOCATION),
                    browserActivity(),
                ) { held ->
                    callback.invoke(origin, Manifest.permission.ACCESS_FINE_LOCATION in held, false)
                }
            }
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            if (!hasNewWindowDelegate) return false
            // The URL is only known once the new window starts loading, so hand
            // the page a throwaway WebView, report the first URL it navigates
            // to, and destroy it.
            val popup = WebView(view.context)
            popup.webViewClient = object : WebViewClient() {
                private var reported = false

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    report(view, request.url.toString())
                    return true
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    report(view, url)
                }

                private fun report(view: WebView, url: String) {
                    if (reported || url == "about:blank") return
                    reported = true
                    send { flutterApi.onNewWindowRequest(id, url) }
                    view.stopLoading()
                    view.post { view.destroy() }
                }
            }
            (resultMsg.obj as WebView.WebViewTransport).webView = popup
            resultMsg.sendToTarget()
            return true
        }
    }

    /** Answers with the first key entry of the PKCS#12 file; anything unreadable cancels the request. */
    private fun proceedWithIdentity(request: ClientCertRequest, response: ClientCertResponseMessage) {
        val bytes = response.pkcs12
        val password = response.password
        if (bytes == null || password == null) {
            request.cancel()
            return
        }
        try {
            val chars = password.toCharArray()
            val store = KeyStore.getInstance("PKCS12")
            store.load(ByteArrayInputStream(bytes), chars)
            val alias = store.aliases().toList().firstOrNull { store.isKeyEntry(it) }
                ?: throw IllegalArgumentException("The PKCS#12 file holds no private key")
            val key = store.getKey(alias, chars) as PrivateKey
            val chain = store.getCertificateChain(alias).map { it as X509Certificate }.toTypedArray()
            request.proceed(key, chain)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot use the client certificate, cancelling: ${e.message}")
            request.cancel()
        }
    }

    private fun SslError.describe(): String = when (primaryError) {
        SslError.SSL_NOTYETVALID -> "The certificate is not valid yet"
        SslError.SSL_EXPIRED -> "The certificate has expired"
        SslError.SSL_IDMISMATCH -> "The certificate does not match the host name"
        SslError.SSL_UNTRUSTED -> "The certificate authority is not trusted"
        SslError.SSL_DATE_INVALID -> "The certificate date is invalid"
        else -> "The certificate is invalid"
    }

    private fun CookieMessage.toSetCookieHeader(): String = buildString {
        append("$name=$value; Domain=$domain; Path=$path")
        expiresMillis?.let {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("GMT")
            append("; Expires=${format.format(Date(it))}")
        }
        if (isSecure) append("; Secure")
        if (isHttpOnly) append("; HttpOnly")
    }

    companion object {
        private const val TAG = "AdvancedWebView"
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val MIN_ZOOM_FACTOR = 0.01f
        private const val MAX_ZOOM_FACTOR = 100f

        @Suppress("DEPRECATION")
        private const val FULLSCREEN_FLAGS = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION

        // Declared <link rel="icon"> (including "shortcut icon"), else the touch icon, else /favicon.ico.
        private val FAVICON_SCRIPT = """
            (function() {
              if (!/^https?:$/.test(location.protocol)) return null;
              var link = document.querySelector('link[rel~="icon" i][href]') ||
                document.querySelector('link[rel~="apple-touch-icon" i][href]');
              return link ? link.href : location.origin + '/favicon.ico';
            })()
        """.trimIndent()
        private const val INTERCEPT_TIMEOUT_MILLIS = 10_000L

        /** Virtual host that serves the app's assets, so pages can load them without `allowFileAccess`. */
        private const val ASSET_DOMAIN = "appassets.androidplatform.net"
        const val ASSET_BASE_URL = "https://$ASSET_DOMAIN/assets/"

        // WebSettings.getMinimumFontSize() default.
        private const val DEFAULT_MINIMUM_FONT_SIZE = 8
        private const val BRIDGE_NAME = "advancedWebViewBridge"

        // Same contract as the iOS shim: callHandler(name, ...args) returns a promise.
        internal fun handlerShim(objectName: String) = """
            (function () {
              if (window.$objectName) return;
              var bridge = window.$BRIDGE_NAME;
              var pending = {};
              var counter = 0;
              var prefix = Math.random().toString(36).slice(2) + '-';
              bridge.onmessage = function (event) {
                var reply = JSON.parse(event.data);
                var call = pending[reply.id];
                if (!call) return;
                delete pending[reply.id];
                if (reply.ok) call.resolve(JSON.parse(reply.value));
                else call.reject(new Error(reply.error));
              };
              window.$objectName = Object.freeze({
                callHandler: function (name) {
                  var args = Array.prototype.slice.call(arguments, 1);
                  return new Promise(function (resolve, reject) {
                    var id = prefix + (++counter);
                    pending[id] = { resolve: resolve, reject: reject };
                    try {
                      bridge.postMessage(JSON.stringify({ id: id, name: String(name), args: JSON.stringify(args) }));
                    } catch (e) {
                      delete pending[id];
                      reject(e);
                    }
                  });
                }
              });
            })();
        """.trimIndent()
    }
}

/**
 * Turns Dart's answer into a WebView response, or null when Android cannot represent it (a status
 * outside the ranges [WebResourceResponse] accepts).
 */
internal fun InterceptResponseMessage.toWebResourceResponse(): WebResourceResponse? {
    val status = statusCode.toInt()
    if (status !in 100..299 && status !in 400..599) {
        Log.w("AdvancedWebView", "Unsupported intercept status $status, letting the request through")
        return null
    }
    val type = mimeType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
    val charset = mimeType.substringAfter("charset=", "").substringBefore(';').trim().trim('"').ifEmpty { null }
    val responseHeaders = headers.filterKeys { !it.equals("Content-Type", ignoreCase = true) }
    val stream = ByteArrayInputStream(body)
    return WebResourceResponse(type, charset, status, reasonPhrase(status), responseHeaders, stream)
}

private fun reasonPhrase(status: Int): String = when (status) {
    200 -> "OK"
    201 -> "Created"
    204 -> "No Content"
    206 -> "Partial Content"
    400 -> "Bad Request"
    401 -> "Unauthorized"
    403 -> "Forbidden"
    404 -> "Not Found"
    500 -> "Internal Server Error"
    else -> if (status < 400) "OK" else "Error"
}
