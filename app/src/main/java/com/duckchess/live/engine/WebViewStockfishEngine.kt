package com.duckchess.live.engine

import android.annotation.SuppressLint
import android.content.Context
import com.duckchess.live.config.SettingsStore
import java.io.File
import java.io.FileInputStream
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WasmEngineFatalException(reason: String) : IOException(reason)

/**
 * Air-gapped headless WebView Stockfish (WASM with automatic ASM.js fallback).
 * Lazily initialized ONLY when native ARM libstockfish.so cannot run (e.g. x86_64 PC emulators like BlueStacks).
 */
class WebViewStockfishEngine(private val context: Context) {
    @Volatile
    private var preferFullEngine = false

    fun setPreferFullEngine(preferFull: Boolean) {
        preferFullEngine = preferFull
    }
    sealed interface EngineEvent {
        object Booted : EngineEvent
        data class UciLine(val text: String) : EngineEvent
        data class Error(val reason: String) : EngineEvent
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val eventQueue = LinkedBlockingQueue<EngineEvent>(QUEUE_CAPACITY)
    private val bootLock = Any()
    private val lifecycleLock = Any()
    private val isDestroyed = AtomicBoolean(false)

    @Volatile
    private var bridgeToken: String = generateHex128()

    @Volatile
    private var bootGeneration: Long = 0L

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var started = false

    @Volatile
    private var permanentlyFailed = false

    @Volatile
    private var bootFailures = 0

    val isReady: Boolean
        get() = started && webView != null && !isDestroyed.get()

    fun ensureStarted(): Boolean {
        val mainLooper = Looper.getMainLooper() ?: run {
            permanentlyFailed = true
            return false
        }
        if (Thread.currentThread() == mainLooper.thread) {
            return false
        }

        synchronized(bootLock) {
            val myGen: Long
            val myToken: String
            val staleWebView: WebView?
            synchronized(lifecycleLock) {
                if (started && webView != null && !isDestroyed.get()) return true
                if (permanentlyFailed) return false
                myGen = ++bootGeneration
                myToken = generateHex128()
                bridgeToken = myToken
                isDestroyed.set(false)
                started = false
                staleWebView = webView
                webView = null
            }
            if (staleWebView != null) {
                teardownWebView(staleWebView)
            }

            eventQueue.clear()
            val sessionDestroyed = AtomicBoolean(false)
            val initLatch = CountDownLatch(1)
            var createErr: Throwable? = null

            mainHandler.post {
                var created: WebView? = null
                try {
                    val alreadyAborted = synchronized(lifecycleLock) {
                        isDestroyed.get() || bootGeneration != myGen
                    }
                    if (alreadyAborted) return@post

                    created = createWebViewInternal(myToken, myGen, sessionDestroyed)
                    var abortCreated = false
                    synchronized(lifecycleLock) {
                        if (isDestroyed.get() || bootGeneration != myGen) {
                            abortCreated = true
                        } else {
                            webView = created
                        }
                    }
                    if (abortCreated) {
                        sessionDestroyed.set(true)
                        destroyWebViewOnMain(created)
                    }
                } catch (t: Throwable) {
                    createErr = t
                    sessionDestroyed.set(true)
                    created?.let { destroyWebViewOnMain(it) }
                } finally {
                    initLatch.countDown()
                }
            }

            val latchOk = try {
                initLatch.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!latchOk || createErr != null || webView == null || isDestroyed.get()) {
                sessionDestroyed.set(true)
                handleBootFailure(myGen)
                return false
            }

            // Stage 1: Wait for authenticated Booted event from engine-host.js (5500ms)
            val bootDeadline = System.currentTimeMillis() + 5500L
            var booted = false
            while (System.currentTimeMillis() < bootDeadline && !isDestroyed.get()) {
                val waitMs = (bootDeadline - System.currentTimeMillis()).coerceIn(1L, 250L)
                when (pollEvent(waitMs)) {
                    null -> continue
                    is EngineEvent.Error -> break
                    EngineEvent.Booted -> {
                        booted = true
                        break
                    }
                    is EngineEvent.UciLine -> continue
                }
            }
            if (!booted) {
                sessionDestroyed.set(true)
                handleBootFailure(myGen)
                return false
            }

            // Stage 2: Wait for uciok (4000ms)
            sendCommand("uci")
            val uciDeadline = System.currentTimeMillis() + 4000L
            var gotUciOk = false
            while (System.currentTimeMillis() < uciDeadline && !isDestroyed.get()) {
                val waitMs = (uciDeadline - System.currentTimeMillis()).coerceIn(1L, 250L)
                when (val ev = pollEvent(waitMs)) {
                    null -> continue
                    is EngineEvent.Error -> break
                    EngineEvent.Booted -> continue
                    is EngineEvent.UciLine -> if (ev.text.trim() == "uciok") {
                        gotUciOk = true
                        break
                    }
                }
            }
            if (!gotUciOk) {
                sessionDestroyed.set(true)
                handleBootFailure(myGen)
                return false
            }

            // Stage 3: Configure Hash and wait for readyok (3000ms)
            sendCommand("setoption name Hash value 16")
            sendCommand("isready")
            val readyDeadline = System.currentTimeMillis() + 3000L
            var gotReadyOk = false
            while (System.currentTimeMillis() < readyDeadline && !isDestroyed.get()) {
                val waitMs = (readyDeadline - System.currentTimeMillis()).coerceIn(1L, 250L)
                when (val ev = pollEvent(waitMs)) {
                    null -> continue
                    is EngineEvent.Error -> break
                    EngineEvent.Booted -> continue
                    is EngineEvent.UciLine -> if (ev.text.trim() == "readyok") {
                        gotReadyOk = true
                        break
                    }
                }
            }
            if (!gotReadyOk) {
                sessionDestroyed.set(true)
                handleBootFailure(myGen)
                return false
            }

            synchronized(lifecycleLock) {
                if (isDestroyed.get() || bootGeneration != myGen || webView == null) {
                    sessionDestroyed.set(true)
                    return false
                }
                bootFailures = 0
                started = true
            }
            return true
        }
    }

    private fun handleBootFailure(expectedGen: Long) {
        var shouldDestroy = false
        synchronized(lifecycleLock) {
            if (bootGeneration == expectedGen) {
                bootFailures++
                if (bootFailures >= 3) {
                    permanentlyFailed = true
                }
                shouldDestroy = true
            }
        }
        if (shouldDestroy) {
            destroy()
        }
    }

    private fun verifyBridgeToken(
        token: String?,
        expectedTokenBytes: ByteArray,
        sessionDestroyed: AtomicBoolean,
        expectedGen: Long
    ): Boolean {
        if (isDestroyed.get() || sessionDestroyed.get() || bootGeneration != expectedGen) {
            return false
        }
        if (token == null || token.length > 128) {
            return false
        }
        val candidateBytes = token.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expectedTokenBytes, candidateBytes)
    }

    private fun enqueueEvent(ev: EngineEvent) {
        if (ev is EngineEvent.UciLine && ev.text.startsWith("info ")) {
            if (eventQueue.remainingCapacity() < TERMINAL_RESERVE_SLOTS) {
                evictOldestInfoLine()
            }
            if (eventQueue.remainingCapacity() < TERMINAL_RESERVE_SLOTS) {
                return
            }
            eventQueue.offer(ev)
            return
        }
        if (!eventQueue.offer(ev)) {
            if (!evictOldestInfoLine()) {
                eventQueue.poll()
            }
            eventQueue.offer(ev)
        }
    }

    private fun evictOldestInfoLine(): Boolean {
        val iter = eventQueue.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (item is EngineEvent.UciLine && item.text.startsWith("info ")) {
                iter.remove()
                return true
            }
        }
        return false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebViewInternal(
        sessionToken: String,
        expectedGen: Long,
        sessionDestroyed: AtomicBoolean
    ): WebView {
        WebView.setWebContentsDebuggingEnabled(false)
        val expectedTokenBytes = sessionToken.toByteArray(StandardCharsets.UTF_8)
        val wv = WebView(context.applicationContext)
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
        } catch (_: Throwable) {
        }
        wv.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            blockNetworkImage = true
            loadsImagesAutomatically = false
            domStorageEnabled = false
            @Suppress("DEPRECATION")
            databaseEnabled = false
            @Suppress("DEPRECATION")
            setGeolocationEnabled(false)
            @Suppress("DEPRECATION")
            saveFormData = false
            @Suppress("DEPRECATION")
            savePassword = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = false
            }
        }

        wv.addJavascriptInterface(object {
            @JavascriptInterface
            fun onBooted(token: String?) {
                if (!verifyBridgeToken(token, expectedTokenBytes, sessionDestroyed, expectedGen)) return
                enqueueEvent(EngineEvent.Booted)
            }

            @JavascriptInterface
            fun onUciLine(token: String?, line: String?) {
                if (!verifyBridgeToken(token, expectedTokenBytes, sessionDestroyed, expectedGen)) return
                if (line == null) return
                val clamped = if (line.length <= MAX_UCI_LINE_CHARS) line else line.substring(0, MAX_UCI_LINE_CHARS)
                enqueueEvent(EngineEvent.UciLine(clamped))
            }

            @JavascriptInterface
            fun onEngineError(token: String?, msg: String?) {
                if (!verifyBridgeToken(token, expectedTokenBytes, sessionDestroyed, expectedGen)) return
                if (msg == null) return
                val clamped = if (msg.length <= MAX_UCI_LINE_CHARS) msg else msg.substring(0, MAX_UCI_LINE_CHARS)
                enqueueEvent(EngineEvent.Error(clamped))
            }
        }, BRIDGE_NAME)

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Air-gapped Stockfish worker: block all external navigation
                return true
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return true
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse {
                if (isDestroyed.get() || sessionDestroyed.get() || bootGeneration != expectedGen) {
                    return forbiddenResponse()
                }
                if (request == null || !request.method.equals("GET", ignoreCase = true)) {
                    return forbiddenResponse()
                }
                val url = request.url ?: return forbiddenResponse()
                if (url.scheme != "https" || url.host != ENGINE_HOST || url.port != -1) {
                    return forbiddenResponse()
                }
                val path = url.path ?: return forbiddenResponse()
                if (path !in ALLOWED_PATHS) {
                    return forbiddenResponse()
                }

                return try {
                    val assetName = path.removePrefix("/")
                    val selectedMode = SettingsStore.get(context).settings.engineMode
                    val fullInstalled = (preferFullEngine || selectedMode == "full") &&
                        StockfishEngineAssets.isFullInstalled(context)
                    val stream: InputStream = when (path) {
                        "/engine-host.js" -> {
                            val script = if (fullInstalled) "/stockfish-19-single.js" else "/stockfish-19-lite-single.js"
                            val prefix = "window.__DUCK_BRIDGE_TOKEN__ = \"$sessionToken\";\n" +
                                "window.__DUCK_ENGINE_SCRIPT__ = \"$script\";\n"
                            val prefixBytes = prefix.toByteArray(StandardCharsets.UTF_8)
                            val body = context.assets.open("engine/engine-host.js").use { it.readBytes() }
                            val combined = ByteArray(prefixBytes.size + body.size)
                            System.arraycopy(prefixBytes, 0, combined, 0, prefixBytes.size)
                            System.arraycopy(body, 0, combined, prefixBytes.size, body.size)
                            ByteArrayInputStream(combined)
                        }
                        "/stockfish-19-single.js", "/stockfish-19-single.wasm" -> {
                            if (!fullInstalled) return forbiddenResponse()
                            FileInputStream(File(StockfishEngineAssets.engineDirectory(context), assetName))
                        }
                        else -> context.assets.open("engine/$assetName")
                    }
                    val mime = when {
                        path.endsWith(".html") -> "text/html"
                        path.endsWith(".wasm") -> "application/wasm"
                        else -> "application/javascript"
                    }
                    val encoding = if (path.endsWith(".wasm")) null else "UTF-8"
                    WebResourceResponse(
                        mime,
                        encoding,
                        200,
                        "OK",
                        STRICT_RESPONSE_HEADERS,
                        stream
                    )
                } catch (_: IOException) {
                    forbiddenResponse()
                } catch (_: Throwable) {
                    forbiddenResponse()
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    sessionDestroyed.set(true)
                    synchronized(lifecycleLock) {
                        if (webView === view) {
                            started = false
                            webView = null
                        }
                    }
                    enqueueEvent(EngineEvent.Error("renderer_gone"))
                    try {
                        view?.removeJavascriptInterface(BRIDGE_NAME)
                    } catch (_: Throwable) {
                    }
                    try {
                        view?.destroy()
                    } catch (_: Throwable) {
                    }
                    return true
                }
                return super.onRenderProcessGone(view, detail)
            }
        }
        wv.loadUrl(ENGINE_WORKER_URL)
        return wv
    }

    fun clearPendingEvents() {
        eventQueue.clear()
    }

    fun sendCommand(cmd: String) {
        if (cmd.isEmpty() || cmd.length > MAX_UCI_CMD_CHARS || cmd.any { it.code !in 0x20..0x7E }) {
            return
        }
        val target = synchronized(lifecycleLock) {
            if (isDestroyed.get()) null else webView
        } ?: return
        val quoted = JSONObject.quote(cmd)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        mainHandler.post {
            try {
                if (!isDestroyed.get() && webView === target) {
                    target.evaluateJavascript("window.sendUci && window.sendUci($quoted);", null)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun pollEvent(timeoutMs: Long): EngineEvent? {
        return try {
            eventQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    fun destroy() {
        val old: WebView?
        synchronized(lifecycleLock) {
            isDestroyed.set(true)
            bootGeneration++
            started = false
            old = webView
            webView = null
        }
        eventQueue.clear()
        enqueueEvent(EngineEvent.Error("destroyed"))
        if (old != null) {
            teardownWebView(old)
        }
    }

    private fun teardownWebView(wv: WebView) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyWebViewOnMain(wv)
        } else {
            mainHandler.post {
                destroyWebViewOnMain(wv)
            }
        }
    }

    private fun destroyWebViewOnMain(wv: WebView) {
        try {
            wv.evaluateJavascript("window.__terminateEngine && window.__terminateEngine();", null)
        } catch (_: Throwable) {
        }
        try {
            wv.removeJavascriptInterface(BRIDGE_NAME)
        } catch (_: Throwable) {
        }
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
        } catch (_: Throwable) {
        }
        try {
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val BRIDGE_NAME = "DuckEngineBridge"
        private const val QUEUE_CAPACITY = 1024
        private const val TERMINAL_RESERVE_SLOTS = 64
        private const val MAX_UCI_LINE_CHARS = 4096
        private const val MAX_UCI_CMD_CHARS = 8_192

        private val SECURE_RANDOM = SecureRandom()
        private val HEX_DIGITS = "0123456789abcdef".toCharArray()

        private fun generateHex128(): String {
            val bytes = ByteArray(16)
            SECURE_RANDOM.nextBytes(bytes)
            val chars = CharArray(32)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_DIGITS[v ushr 4]
                chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
            }
            return String(chars)
        }

        val ENGINE_HOST: String = "engine-${generateHex128()}.appassets.androidplatform.net"
        private val ENGINE_WORKER_URL: String = "https://$ENGINE_HOST/engine-worker.html"

        private val ALLOWED_PATHS = setOf(
            "/engine-worker.html",
            "/engine-host.js",
            "/stockfish-19-lite-single.js",
            "/stockfish-19-lite-single.wasm",
            "/stockfish-19-single.js",
            "/stockfish-19-single.wasm",
            "/stockfish-19-asm.js"
        )

        private val STRICT_RESPONSE_HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'self' 'wasm-unsafe-eval' blob:; connect-src 'self'; worker-src 'self' blob:; img-src 'none'; style-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "X-Content-Type-Options" to "nosniff",
            "Cache-Control" to "no-store"
        )

        private fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Forbidden",
            STRICT_RESPONSE_HEADERS,
            ByteArrayInputStream(ByteArray(0))
        )
    }
}
