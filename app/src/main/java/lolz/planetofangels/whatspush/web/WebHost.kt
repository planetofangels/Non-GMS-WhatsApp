package lolz.planetofangels.whatspush.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.net.Uri
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ConsoleMessage
import android.graphics.Bitmap
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import lolz.planetofangels.whatspush.log.AppLog
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class WebHost(
    private val app: Context,
    private val listener: Listener,
    private val catchUpTimers: () -> Boolean,
) {
    interface Listener {
        fun onPageMessage(msg: JSONObject)
        fun onPageStarted()
        fun onPageFinished()
        fun onLoadError(reason: String)
        fun onRendererGone(crashed: Boolean)
    }

    private val contextHolder = MutableContextWrapper(app)
    private var reply: JavaScriptReplyProxy? = null
    private val bridgeName = "_" + randomName()

    var webView: WebView? = null
        private set
    var shown = false
        private set

    private var park: FrameLayout? = null

    // requests per host since the last checkup; "blocked" counts media refused while hidden
    private val requests = ConcurrentHashMap<String, AtomicInteger>()
    private val blocked = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var hiddenForRequests = true
    private var serviceWorkerClientSet = false

    val supported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    @SuppressLint("SetJavaScriptEnabled")
    fun create() {
        if (webView != null) return
        val wv = WebView(contextHolder)
        webView = wv
        reply = null

        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            blockNetworkImage = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = desktopUserAgent()
        }
        applyUserAgentMetadata(wv)
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, false)
        }

        WebViewCompat.addWebMessageListener(wv, bridgeName, setOf(ORIGIN)) { _, message, _, isMainFrame, replyProxy ->
            if (!isMainFrame) return@addWebMessageListener
            reply = replyProxy
            val data = message.data ?: return@addWebMessageListener
            val json = runCatching { JSONObject(data) }.getOrNull() ?: return@addWebMessageListener
            listener.onPageMessage(json)
        }
        WebViewCompat.addDocumentStartJavaScript(wv, pageScript(), setOf(ORIGIN))

        installServiceWorkerClient()
        wv.webViewClient = Client()
        wv.webChromeClient = Chrome()
        layoutOffscreen(wv)
        parkInWindow(wv)
        wv.loadUrl(URL)
        AppLog.info("WebView created (${WebViewCompat.getCurrentWebViewPackage(app)?.versionName ?: "unknown"})")
    }

    fun reload() {
        val wv = webView ?: return
        AppLog.info("Reloading WhatsApp Web")
        reply = null
        wv.loadUrl(URL)
    }

    fun probe() = post(JSONObject().put("t", "probe"))

    fun destroy() {
        val wv = webView ?: return
        webView = null
        reply = null
        (wv.parent as? ViewGroup)?.removeView(wv)
        removePark()
        runCatching {
            wv.stopLoading()
            wv.destroy()
        }
    }

    fun show(activity: Context, container: ViewGroup) {
        val wv = webView ?: return
        contextHolder.baseContext = activity
        (wv.parent as? ViewGroup)?.removeView(wv)
        removePark()
        container.addView(wv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        wv.settings.blockNetworkImage = false
        shown = true
        hiddenForRequests = false
        post(JSONObject().put("t", "visible").put("v", true))
    }

    fun hide() {
        val wv = webView ?: return
        shown = false
        hiddenForRequests = true
        post(JSONObject().put("t", "visible").put("v", false))
        (wv.parent as? ViewGroup)?.removeView(wv)
        contextHolder.baseContext = app
        wv.settings.blockNetworkImage = true
        layoutOffscreen(wv)
        parkInWindow(wv)
    }

    // outside a window chromium redraws every vsync, and onPause would freeze the page's timers.
    // The page sits in a window on a private virtual display: no permission, no system notice,
    // and the display refreshes once a second so the frame loop stays cheap.
    private var parkDisplay: VirtualDisplay? = null
    private var parkReader: ImageReader? = null

    private fun parkDisplay(): Display? {
        parkDisplay?.let { return it.display }
        return runCatching {
            val reader = ImageReader.newInstance(PARK_SIZE, PARK_SIZE, PixelFormat.RGBA_8888, 2)
            // nothing looks at the frames; drop them so the display never stalls
            reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, null)
            val config = VirtualDisplayConfig.Builder("WA Push", PARK_SIZE, PARK_SIZE, PARK_DPI)
                .setSurface(reader.surface)
                .setRequestedRefreshRate(PARK_HZ)
                .build()
            val vd = app.getSystemService(DisplayManager::class.java).createVirtualDisplay(config, null, null)
                ?: error("no virtual display")
            parkReader = reader
            parkDisplay = vd
            vd.display
        }.onFailure { AppLog.warn("Can't create the page's display: ${it::class.java.simpleName}") }.getOrNull()
    }

    private fun parkInWindow(wv: WebView) {
        if (park != null) return
        runCatching {
            val display = parkDisplay() ?: error("no display")
            val type = WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION
            val windowContext = app.createWindowContext(display, type, null)
            val holder = ParkLayout(windowContext)
            holder.addView(wv)
            val params = WindowManager.LayoutParams(
                1, 1,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
                title = "WA Push"
            }
            windowContext.getSystemService(WindowManager::class.java).addView(holder, params)
            park = holder
        }.onFailure {
            AppLog.warn("Can't park the page in a window: ${it::class.java.simpleName}")
            (wv.parent as? ViewGroup)?.removeView(wv)
            layoutOffscreen(wv)
        }
    }

    fun repark() {
        val wv = webView ?: return
        if (shown || park != null) return
        (wv.parent as? ViewGroup)?.removeView(wv)
        parkInWindow(wv)
        if (park != null) AppLog.info("Page moved to its window")
    }

    private fun removePark() {
        val holder = park ?: return
        park = null
        holder.removeAllViews()
        runCatching { holder.context.getSystemService(WindowManager::class.java).removeView(holder) }
    }

    private class ParkLayout(context: Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            for (i in 0 until childCount) {
                getChildAt(i).measure(
                    View.MeasureSpec.makeMeasureSpec(OFFSCREEN_W, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(OFFSCREEN_H, View.MeasureSpec.EXACTLY),
                )
            }
            setMeasuredDimension(1, 1)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in 0 until childCount) getChildAt(i).layout(0, 0, OFFSCREEN_W, OFFSCREEN_H)
        }
    }

    /** Counts the request; refuses media downloads while nobody is looking at the page. */
    private fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val host = request.url.host ?: return null
        requests.getOrPut(host) { AtomicInteger() }.incrementAndGet()
        if (!hiddenForRequests || !isMediaHost(host)) return null
        blocked.getOrPut(host) { AtomicInteger() }.incrementAndGet()
        return WebResourceResponse(
            "text/plain", "utf-8", 404, "Not Found",
            mapOf("Access-Control-Allow-Origin" to ORIGIN, "Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0)),
        )
    }

    /** "host n (m blocked)" for the busiest hosts since the last call, or null if there were none. */
    fun takeRequestStats(): String? {
        if (requests.isEmpty()) return null
        val snapshot = requests.entries.map { it.key to it.value.getAndSet(0) }.filter { it.second > 0 }
        val blockedNow = blocked.entries.associate { it.key to it.value.getAndSet(0) }
        requests.clear()
        blocked.clear()
        if (snapshot.isEmpty()) return null
        return snapshot.sortedByDescending { it.second }.take(8).joinToString(", ") { (host, n) ->
            val b = blockedNow[host] ?: 0
            if (b > 0) "$host $n ($b blocked)" else "$host $n"
        }
    }

    private fun installServiceWorkerClient() {
        if (serviceWorkerClientSet) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) return
        runCatching {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                    intercept(request)
            })
            serviceWorkerClientSet = true
        }.onFailure { AppLog.warn("Can't watch service worker requests: ${it::class.java.simpleName}") }
    }

    private fun post(msg: JSONObject) {
        runCatching { reply?.postMessage(msg.toString()) }
            .onFailure { AppLog.warn("Posting to page failed: ${it::class.java.simpleName}") }
    }

    private fun pageScript(): String =
        app.assets.open("page.js").bufferedReader().use { it.readText() }.replace("__BRIDGE_NAME__", bridgeName)
            .replace("__CATCH_UP__", catchUpTimers().toString())

    private fun layoutOffscreen(wv: WebView) {
        val w = View.MeasureSpec.makeMeasureSpec(OFFSCREEN_W, View.MeasureSpec.EXACTLY)
        val h = View.MeasureSpec.makeMeasureSpec(OFFSCREEN_H, View.MeasureSpec.EXACTLY)
        wv.measure(w, h)
        wv.layout(0, 0, OFFSCREEN_W, OFFSCREEN_H)
    }

    private fun chromeMajor(): String =
        Regex("Chrome/(\\d+)").find(WebSettings.getDefaultUserAgent(app))?.groupValues?.get(1) ?: "140"

    private fun desktopUserAgent(): String =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/${chromeMajor()}.0.0.0 Safari/537.36"

    private fun applyUserAgentMetadata(wv: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            AppLog.warn("WebView can't set client hints; it may look like a phone to WhatsApp")
            return
        }
        val major = chromeMajor()
        val full = "$major.0.0.0"
        fun brand(name: String, version: String, fullVersion: String) =
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand(name).setMajorVersion(version).setFullVersion(fullVersion).build()
        val metadata = UserAgentMetadata.Builder()
            .setBrandVersionList(
                listOf(
                    brand("Google Chrome", major, full),
                    brand("Chromium", major, full),
                    brand("Not_A Brand", "24", "24.0.0.0"),
                ),
            )
            .setFullVersion(full)
            .setPlatform("Linux")
            .setPlatformVersion("6.8.0")
            .setArchitecture("x86")
            .setBitness(64)
            .setModel("")
            .setMobile(false)
            .setWow64(false)
            .build()
        WebSettingsCompat.setUserAgentMetadata(wv.settings, metadata)
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            intercept(request)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            if (uri.scheme == "https" && uri.host == HOST) return false

            if (shown && request.hasGesture()) {
                runCatching {
                    app.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (Uri.parse(url).host == HOST) listener.onPageStarted()
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (Uri.parse(url).host == HOST) listener.onPageFinished()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) listener.onLoadError("error ${error.errorCode}")
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame && response.statusCode >= 400) listener.onLoadError("HTTP ${response.statusCode}")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view == webView) {
                destroy()
                listener.onRendererGone(detail.didCrash())
            } else {
                runCatching { view.destroy() }
            }
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
            callback.invoke(origin, false, false)

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean = false

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
    }

    companion object {
        const val HOST = "web.whatsapp.com"
        const val ORIGIN = "https://web.whatsapp.com"
        const val URL = "https://web.whatsapp.com/"
        private const val OFFSCREEN_W = 1280
        private const val OFFSCREEN_H = 800
        private const val PARK_SIZE = 16
        private const val PARK_DPI = 160
        private const val PARK_HZ = 1f

        /** WhatsApp's media servers: photos, videos, voice notes, stickers, statuses, profile pictures. */
        fun isMediaHost(host: String): Boolean {
            val h = host.lowercase()
            if (!h.endsWith(".whatsapp.net")) return false
            return h.startsWith("mmg.") || h.startsWith("pps.") || h.startsWith("media")
        }

        private fun randomName(): String {
            val chars = "abcdefghijklmnopqrstuvwxyz"
            val rnd = SecureRandom()
            return (1..12).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
        }
    }
}
