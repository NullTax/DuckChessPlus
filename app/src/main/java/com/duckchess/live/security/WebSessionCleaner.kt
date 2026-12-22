package com.duckchess.live.security

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import com.duckchess.live.config.SettingsStore

/**
 * Centralized, race-free WebView credential & session wipe routine callable from both
 * `InAppChessActivity` (with an active `WebView`) and `LiveMainActivity` (without an active `WebView`).
 *
 * Execution sequence prevents SPA `beforeunload` / in-flight XHRs from re-writing cookies or localStorage
 * AND waits for ServiceWorker / CacheStorage unregistration Promises to settle before navigating to `about:blank`:
 * 1. Stop active network loads, execute ServiceWorker + CacheStorage + Storage cleanup on active HTTPS origin,
 *    and allow 260ms for Chromium's async ServiceWorker/CacheStorage promises to settle before `about:blank`.
 * 2. Navigate to `about:blank`, then wipe `WebStorage` (localStorage / IndexedDB), `WebViewDatabase`
 *    (HTTP Auth & Form DB), HTTP disk cache, browsing history, form popups, and SSL session preferences.
 * 3. Reset persisted `inAppChessUrl` to the clean default Chess.com URL.
 * 4. Remove all cookies via `CookieManager.removeAllCookies` and wait for its async completion callback
 *    before flushing `CookieMonster` to disk and invoking `onComplete`.
 */
object WebSessionCleaner {

    private const val SW_SETTLE_DELAY_MS = 260L

    private const val SW_AND_CACHE_CLEANUP_JS =
        "(function(){try{" +
            "try{window.localStorage&&window.localStorage.clear();}catch(e){}" +
            "try{window.sessionStorage&&window.sessionStorage.clear();}catch(e){}" +
            "var tasks=[];" +
            "if(navigator.serviceWorker&&navigator.serviceWorker.getRegistrations){" +
            "tasks.push(navigator.serviceWorker.getRegistrations().then(function(rs){" +
            "return Promise.all(rs.map(function(r){return r.unregister();}));}));}" +
            "if(window.caches&&caches.keys){" +
            "tasks.push(caches.keys().then(function(ks){" +
            "return Promise.all(ks.map(function(k){return caches.delete(k);}));}));}" +
            "return Promise.all(tasks).then(function(){return true;});" +
            "}catch(e){return false;}})();"

    private val OAUTH_ORIGINS_TO_PURGE = listOf(
        "https://accounts.google.com" to ".google.com",
        "https://myaccount.google.com" to ".google.com",
        "https://gds.google.com" to ".google.com",
        "https://consent.google.com" to ".google.com",
        "https://accounts.youtube.com" to ".youtube.com",
        "https://www.youtube.com" to ".youtube.com",
        "https://appleid.apple.com" to ".apple.com",
        "https://idmsa.apple.com" to ".apple.com",
        "https://www.facebook.com" to ".facebook.com",
        "https://m.facebook.com" to ".facebook.com",
        "https://login.microsoftonline.com" to ".microsoftonline.com",
        "https://login.live.com" to ".live.com",
        "https://discord.com" to ".discord.com",
        "https://id.twitch.tv" to ".twitch.tv"
    )

    /**
     * Immediately expires and flushes master third-party SSO / OAuth provider cookies
     * (`accounts.google.com`, `appleid.apple.com`, `facebook.com`, `login.microsoftonline.com`, etc.)
     * once an OAuth redirect finishes and lands back on Chess.com / Lichess!
     * Preserves 100% of first-party Chess.com / Lichess session cookies while preventing master
     * Google/Apple SSO cookies from lingering at rest in `app_webview/Default/Cookies`.
     */
    fun purgeExternalOAuthProviderCookiesOnly() {
        try {
            val cm = CookieManager.getInstance()
            var modified = false
            for ((origin, parentDomain) in OAUTH_ORIGINS_TO_PURGE) {
                val cookieHeader = cm.getCookie(origin) ?: continue
                val pairs = cookieHeader.split(';')
                for (pair in pairs) {
                    val eqIdx = pair.indexOf('=')
                    val name = (if (eqIdx >= 0) pair.substring(0, eqIdx) else pair).trim()
                    if (name.isEmpty()) continue
                    cm.setCookie(
                        origin,
                        "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Secure"
                    )
                    cm.setCookie(
                        origin,
                        "$name=; Domain=$parentDomain; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Secure"
                    )
                    modified = true
                }
            }
            if (modified) {
                cm.flush()
            }
        } catch (_: Throwable) {
        }
    }

    fun clearAllWebSessionData(
        context: Context,
        settingsStore: SettingsStore,
        activeWebView: WebView? = null,
        onBeforeNavigateBlank: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        val runOnMain = Runnable {
            onBeforeNavigateBlank?.invoke()

            val finishNativeWipe = Runnable {
                if (activeWebView != null) {
                    try {
                        activeWebView.loadUrl("about:blank")
                    } catch (_: Throwable) {
                    }
                }

                // 2. Wipe DOM Storage (IndexedDB, localStorage)
                try {
                    WebStorage.getInstance().deleteAllData()
                } catch (_: Throwable) {
                }

                // 3. Wipe WebViewDatabase (HTTP Basic/Digest Auth credentials & persisted form data)
                try {
                    val db = WebViewDatabase.getInstance(context.applicationContext)
                    db.clearHttpAuthUsernamePassword()
                    @Suppress("DEPRECATION")
                    db.clearFormData()
                } catch (_: Throwable) {
                }

                // 4. Wipe HTTP disk cache, history, form autocomplete, and SSL session preferences
                if (activeWebView != null) {
                    try {
                        activeWebView.clearCache(true)
                        activeWebView.clearFormData()
                        activeWebView.clearHistory()
                        activeWebView.clearSslPreferences()
                    } catch (_: Throwable) {
                    }
                } else {
                    var tempWebView: WebView? = null
                    try {
                        tempWebView = WebView(context.applicationContext)
                        tempWebView.clearCache(true)
                        tempWebView.clearSslPreferences()
                    } catch (_: Throwable) {
                    } finally {
                        try {
                            tempWebView?.destroy()
                        } catch (_: Throwable) {
                        }
                    }
                }

                // 5. Reset persisted URL in SettingsStore to clean default
                try {
                    settingsStore.update { it.copy(inAppChessUrl = UrlSecurityValidator.DEFAULT_SAFE_CHESS_URL) }
                } catch (_: Throwable) {
                }

                // 6. Remove all cookies asynchronously, flush to disk only AFTER completion, then notify caller
                try {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies {
                        try {
                            cm.flush()
                        } catch (_: Throwable) {
                        }
                        activeWebView?.let { wv ->
                            try {
                                wv.clearHistory()
                            } catch (_: Throwable) {
                            }
                        }
                        onComplete?.invoke()
                    }
                } catch (_: Throwable) {
                    onComplete?.invoke()
                }
            }

            // 1. Kick off ServiceWorker + CacheStorage async cleanup while HTTPS origin is still mounted
            if (activeWebView != null) {
                var needsSwDelay = false
                try {
                    activeWebView.stopLoading()
                    val currentUrl = activeWebView.url.orEmpty()
                    if (currentUrl.startsWith("https://", ignoreCase = true)) {
                        needsSwDelay = true
                        activeWebView.evaluateJavascript(SW_AND_CACHE_CLEANUP_JS, null)
                    }
                } catch (_: Throwable) {
                    needsSwDelay = false
                }
                if (needsSwDelay) {
                    mainHandler.postDelayed(finishNativeWipe, SW_SETTLE_DELAY_MS)
                } else {
                    finishNativeWipe.run()
                }
            } else {
                finishNativeWipe.run()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runOnMain.run()
        } else {
            mainHandler.post(runOnMain)
        }
    }
}
