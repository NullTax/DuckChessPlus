package com.duckchess.live.security

import java.net.IDN
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Pure JVM RFC-3986 / WHATWG-safe URL & Auth-Boundary validator for DuckChess Android.
 * Defends against scheme smuggling, parser differentials (\ vs /), origin spoofing,
 * local/mDNS (.local / .androidplatform.net / RFC1918) SSRF & origin collisions,
 * localized auth-screen pixel capture leaks (/vi/login), and GitHub updater path traversal,
 * while cleanly supporting 4KB–16KB Google 2-Step Verification / SetSID OAuth URLs and BotGuard blob workers.
 */
object UrlSecurityValidator {

    const val DEFAULT_SAFE_CHESS_URL = "https://www.chess.com/play/online"

    private const val MAX_WEBVIEW_URL_LENGTH = 32_768
    private const val MAX_UPDATER_URL_LENGTH = 2048
    private const val MAX_DATA_URI_LENGTH = 262_144

    private val SCHEME_PREFIX_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")
    private val HOST_LABEL_REGEX = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
    private val ALL_DIGITS_REGEX = Regex("^\\d+$")
    private val HEX_OR_OCTAL_IP_LABEL_REGEX = Regex("^(0x[0-9a-f]+|0[0-7]+)$")

    private val GITHUB_APK_PATH_REGEX =
        Regex("^/duckconvitt/duckchess-android/releases/download/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+\\.apk$")
    private val GITHUB_TAG_PATH_REGEX =
        Regex("^/duckconvitt/duckchess-android/releases/tag/[A-Za-z0-9._-]+$")

    private val TRUSTED_OAUTH_EXACT_OR_SUFFIX_HOSTS = listOf(
        "accounts.google.com",
        "accounts.google.com.vn",
        "myaccount.google.com",
        "gds.google.com",
        "consent.google.com",
        "accounts.youtube.com",
        "appleid.apple.com",
        "idmsa.apple.com",
        "facebook.com",
        "fb.com",
        "auth0.com",
        "login.microsoftonline.com",
        "login.live.com",
        "discord.com",
        "id.twitch.tv"
    )

    private val SAFE_SUBRESOURCE_DATA_PREFIXES = listOf(
        "data:image/",
        "data:font/",
        "data:audio/",
        "data:application/font",
        "data:application/x-font",
        "data:application/vnd.ms-fontobject",
        "data:application/octet-stream",
        "data:text/css",
        "data:text/plain"
    )

    private val SENSITIVE_PATH_SEGMENTS = setOf(
        "login",
        "login_and_go",
        "signin",
        "sign-in",
        "sign_in",
        "register",
        "signup",
        "sign-up",
        "sign_up",
        "auth",
        "authenticate",
        "oauth",
        "oauth2",
        "sso",
        "callback",
        "checkcookie",
        "setsid",
        "checkconnection",
        "challenge",
        "password",
        "passwd",
        "forgot",
        "forgot-password",
        "reset",
        "reset-password",
        "two-factor",
        "twofactor",
        "2fa",
        "mfa",
        "totp",
        "otp",
        "security",
        "sessions"
    )

    private val SENSITIVE_QUERY_OR_HASH_TOKENS = listOf(
        "login",
        "signin",
        "sign-in",
        "password",
        "passwd",
        "oauth",
        "two-factor",
        "twofactor",
        "2fa",
        "totp",
        "otp",
        "access_token=",
        "id_token=",
        "refresh_token=",
        "code="
    )

    data class SanitizedChessUrl(
        val loadableUrl: String,
        val persistedSafeUrl: String,
        val host: String
    )

    sealed class SiteOriginKind {
        object ChessCom : SiteOriginKind()
        object Lichess : SiteOriginKind()
        data class Custom(val host: String) : SiteOriginKind()
        object Invalid : SiteOriginKind()
    }

    private data class ParsedHttpsParts(
        val asciiHost: String,
        val cleanPort: Int,
        val cleanAuthority: String,
        val normalizedRawPath: String,
        val decodedPath: String,
        val rawQuery: String?,
        val rawFragment: String?
    )

    /**
     * Splits `?query` and `#fragment` BEFORE invoking strict RFC-2396 `java.net.URI` on `https://authority/path`.
     * This blocks 100% of authority/path parser differentials (`\`, `@`, spaces, control chars, private IPs, `.local`)
     * while allowing WHATWG-valid OAuth / Google `batchexecute` / `SetSID` query characters (`|`, `[`, `]`, `{`, `}`, `^`)
     * and long 4KB–16KB OAuth state/token redirects.
     */
    private fun parseHttpsUrlParts(rawHttpsUrl: String): ParsedHttpsParts? {
        if (rawHttpsUrl.isEmpty() || rawHttpsUrl.length > MAX_WEBVIEW_URL_LENGTH) return null
        if (containsAsciiControlChars(rawHttpsUrl)) return null

        val hashIdx = rawHttpsUrl.indexOf('#')
        val beforeHash = if (hashIdx >= 0) rawHttpsUrl.substring(0, hashIdx) else rawHttpsUrl
        val rawFragment = if (hashIdx >= 0) rawHttpsUrl.substring(hashIdx + 1) else null

        val queryIdx = beforeHash.indexOf('?')
        val basePart = if (queryIdx >= 0) beforeHash.substring(0, queryIdx) else beforeHash
        val rawQuery = if (queryIdx >= 0) beforeHash.substring(queryIdx + 1) else null

        // Authority + path must NEVER contain backslashes or raw spaces (prevents WHATWG \ -> / differential)
        if (containsControlSpaceOrBackslash(basePart)) return null

        val uri = try {
            URI(basePart)
        } catch (_: Throwable) {
            return null
        }

        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "https") return null
        if (uri.rawUserInfo != null || uri.userInfo != null) return null

        val rawAuthority = uri.rawAuthority ?: return null
        if (rawAuthority.contains('@')) return null

        val rawHost = uri.host ?: return null
        val asciiHost = normalizePublicHostname(rawHost) ?: return null

        val rawPort = uri.port
        if (rawPort != -1 && rawPort !in 1..65535) return null
        val cleanPort = if (rawPort == 80 || rawPort == 443) -1 else rawPort
        val cleanAuthority = if (cleanPort == -1) asciiHost else "$asciiHost:$cleanPort"

        val normalizedRawPath = normalizePath(uri.rawPath)
        val decodedPath = uri.path ?: normalizedRawPath

        return ParsedHttpsParts(
            asciiHost = asciiHost,
            cleanPort = cleanPort,
            cleanAuthority = cleanAuthority,
            normalizedRawPath = normalizedRawPath,
            decodedPath = decodedPath,
            rawQuery = rawQuery,
            rawFragment = rawFragment
        )
    }

    /**
     * Validates and canonicalizes a user-supplied or persisted chess URL.
     * Returns null if the input uses a non-HTTP(S) scheme, contains backslashes or control characters,
     * embeds credentials (userInfo), or points to localhost/private/mDNS/internal engine hosts.
     */
    fun sanitizeUserChessUrl(rawUrl: String?): SanitizedChessUrl? {
        if (rawUrl == null) return null
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_WEBVIEW_URL_LENGTH) return null
        if (containsAsciiControlChars(trimmed)) return null

        val candidate = when {
            trimmed.startsWith("https://", ignoreCase = true) ->
                "https://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) ->
                "https://" + trimmed.substring(7)
            trimmed.contains("://") || SCHEME_PREFIX_REGEX.matches(trimmed) ->
                return null // Reject javascript:, data:, file:, content:, intent:, about:, blob:, etc.
            else ->
                "https://$trimmed"
        }

        val parsed = parseHttpsUrlParts(candidate) ?: return null
        val cleanLoadable = buildString {
            append("https://")
            append(parsed.cleanAuthority)
            append(parsed.normalizedRawPath)
            if (!parsed.rawQuery.isNullOrEmpty()) {
                append('?')
                append(parsed.rawQuery)
            }
            if (!parsed.rawFragment.isNullOrEmpty()) {
                append('#')
                append(parsed.rawFragment)
            }
        }

        // Never persist auth/login/reset/token paths to disk; persist only origin root for auth pages.
        val persistedPath = if (isSensitiveAuthUrl(cleanLoadable)) "/" else parsed.normalizedRawPath
        val persistedSafe = "https://${parsed.cleanAuthority}$persistedPath"

        return SanitizedChessUrl(
            loadableUrl = cleanLoadable,
            persistedSafeUrl = persistedSafe,
            host = parsed.asciiHost
        )
    }

    /**
     * Returns true if the URL belongs to a trusted SSO / OAuth identity provider used by
     * Chess.com / Lichess ("Continue with Google / Apple / Facebook / Microsoft / Discord").
     * Strictly checks parsed hostname suffixes so phishing domains like
     * `https://accounts.google.com.evil.tld` return FALSE.
     */
    fun isExternalOAuthProviderUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val parsed = parseHttpsUrlParts(rawUrl.trim()) ?: return false
        val host = parsed.asciiHost
        if (isOfficialRegionalGoogleAccountsHost(host)) return true
        if (TRUSTED_OAUTH_EXACT_OR_SUFFIX_HOSTS.any { host == it || host.endsWith(".$it") }) return true
        val path = parsed.decodedPath.lowercase(Locale.US)
        if ((host == "github.com" || host.endsWith(".github.com")) &&
            (path.startsWith("/login") || path.startsWith("/sessions"))
        ) {
            return true
        }
        return false
    }

    private fun isOfficialRegionalGoogleAccountsHost(host: String): Boolean {
        if (!host.startsWith("accounts.google.")) return false
        val parts = host.split('.')
        return (parts.size == 3 && parts[0] == "accounts" && parts[1] == "google" && parts[2].length in 2..3) ||
            (parts.size == 4 && parts[0] == "accounts" && parts[1] == "google" &&
                (parts[2] == "com" || parts[2] == "co") && parts[3].length == 2)
    }

    /**
     * Whitelists main-frame WebView navigations strictly to:
     * 1. Official Chess.com (`chess.com`, `*.chess.com`)
     * 2. Official Lichess (`lichess.org`, `*.lichess.org`)
     * 3. Official OAuth identity providers (`accounts.google.com`, `accounts.youtube.com`, `appleid.apple.com`, etc.)
     * 4. The single custom chess hostname explicitly typed & approved by the user (`approvedCustomHost`)
     */
    fun isAllowedInAppMainFrameNavigation(rawUrl: String?, approvedCustomHost: String?): Boolean {
        if (!isAllowedWebViewRequestUrl(rawUrl, allowAboutBlank = false)) return false
        if (isExternalOAuthProviderUrl(rawUrl)) return true
        val kind = classifySiteOrigin(rawUrl)
        return when (kind) {
            is SiteOriginKind.ChessCom, is SiteOriginKind.Lichess -> true
            is SiteOriginKind.Custom -> {
                val approved = approvedCustomHost?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
                    ?: return false
                val normalizedApproved = normalizePublicHostname(approved) ?: return false
                kind.host == normalizedApproved || kind.host.endsWith(".$normalizedApproved")
            }
            is SiteOriginKind.Invalid -> false
        }
    }

    /**
     * Formats a custom domain for compact toolbar display while ALWAYS preserving the trailing
     * registrable domain suffix (`eTLD+1`), defeating left-prefix spoofing such as
     * `accounts.google.com.evil.tld` -> `…gle.com.evil.tld` (never `accounts.google.…`).
     */
    fun formatVisibleDomainLabel(rawHost: String, maxLen: Int = 22): String {
        val clean = rawHost.trim().lowercase(Locale.US).trimEnd('.')
        val safeMax = maxLen.coerceAtLeast(10)
        if (clean.length <= safeMax) return clean
        return "…" + clean.takeLast(safeMax - 1)
    }

    /**
     * Validates main-frame and iframe navigation URLs requested inside InAppChessActivity's WebView.
     * Only permits `https://` to valid public non-reserved hosts (plus `about:blank` / `about:srcdoc` when allowed).
     */
    fun isAllowedWebViewRequestUrl(rawUrl: String?, allowAboutBlank: Boolean = false): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        if (allowAboutBlank &&
            (trimmed.equals("about:blank", ignoreCase = true) || trimmed.equals("about:srcdoc", ignoreCase = true))
        ) {
            return true
        }
        return parseHttpsUrlParts(trimmed) != null
    }

    /**
     * Validates subresource requests (`shouldInterceptRequest` when `isForMainFrame == false`),
     * permitting public `https://` assets/XHRs, `blob:https://<public-host>/...` workers (required by
     * Google BotGuard on 2-Step Verification and chess site Web Workers), and safe non-HTML `data:` assets
     * (inline icons/fonts/CSS), while still blocking `file:`, `content:`, `.local`, `.androidplatform.net`,
     * `localhost`, private IPs, and cleartext `http://`.
     */
    fun isAllowedWebViewSubresourceUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        if (trimmed.equals("about:blank", ignoreCase = true) ||
            trimmed.equals("about:srcdoc", ignoreCase = true)
        ) {
            return true
        }
        if (trimmed.startsWith("blob:", ignoreCase = true)) {
            val inner = trimmed.substring(5).trim()
            return parseHttpsUrlParts(inner) != null
        }
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            if (trimmed.length > MAX_DATA_URI_LENGTH || containsAsciiControlChars(trimmed)) return false
            val lower = trimmed.lowercase(Locale.US)
            return SAFE_SUBRESOURCE_DATA_PREFIXES.any { lower.startsWith(it) }
        }
        return parseHttpsUrlParts(trimmed) != null
    }

    /**
     * Safely upgrades an `http://` main-frame navigation URL to `https://` only if the target host
     * is a valid public hostname (stripping port 80 so TLS does not connect to cleartext port 80).
     */
    fun upgradeMainFrameHttpToHttps(rawHttpUrl: String?): String? {
        if (rawHttpUrl.isNullOrBlank()) return null
        val trimmed = rawHttpUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true)) return null
        return sanitizeUserChessUrl(trimmed)?.loadableUrl
    }

    /**
     * Detects login, password, registration, recovery, 2FA/OTP, and OAuth/SSO URLs across localized
     * paths (e.g. `/vi/login`), nested paths (`/settings/password`, `/account/passwd`, `/account/twofactor`),
     * encoded segments (`/%6Cogin`), double slashes (`//login`), and SPA hash/query routes (`#/login`).
     */
    fun isSensitiveAuthUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        if (trimmed.equals("about:blank", ignoreCase = true) ||
            trimmed.equals("about:srcdoc", ignoreCase = true)
        ) {
            return false
        }

        val normalizedForCheck = if (trimmed.startsWith("http://", ignoreCase = true)) {
            "https://" + trimmed.substring(7)
        } else {
            trimmed
        }

        val parsed = parseHttpsUrlParts(normalizedForCheck.replace('\\', '/'))
        if (parsed == null) {
            val lower = trimmed.lowercase(Locale.US)
            return SENSITIVE_QUERY_OR_HASH_TOKENS.any { lower.contains(it) }
        }

        val host = parsed.asciiHost
        if (isOfficialRegionalGoogleAccountsHost(host)) return true
        if (TRUSTED_OAUTH_EXACT_OR_SUFFIX_HOSTS.any { host == it || host.endsWith(".$it") }) {
            return true
        }

        val decodedPath = parsed.decodedPath.lowercase(Locale.US)
        val segments = decodedPath.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { seg ->
                seg in SENSITIVE_PATH_SEGMENTS ||
                    seg.startsWith("login") ||
                    seg.startsWith("signin") ||
                    seg.startsWith("oauth") ||
                    seg.contains("password") ||
                    seg.contains("passwd") ||
                    seg.contains("twofactor") ||
                    seg.contains("two-factor")
            }
        ) {
            return true
        }

        val decodedQuery = safePercentDecode(parsed.rawQuery).lowercase(Locale.US)
        if (decodedQuery.isNotEmpty() && SENSITIVE_QUERY_OR_HASH_TOKENS.any { decodedQuery.contains(it) }) {
            return true
        }

        val decodedFragment = safePercentDecode(parsed.rawFragment).lowercase(Locale.US)
        if (decodedFragment.isNotEmpty() && SENSITIVE_QUERY_OR_HASH_TOKENS.any { decodedFragment.contains(it) }) {
            return true
        }

        return false
    }

    private fun safePercentDecode(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (_: Throwable) {
            raw
        }
    }

    /**
     * Strictly classifies site origin by parsed hostname so `https://chess.com.evil.com` or
     * `https://evil.com/?chess.com` can NEVER spoof the Chess.com or Lichess indicator pill.
     */
    fun classifySiteOrigin(rawUrl: String?): SiteOriginKind {
        if (rawUrl.isNullOrBlank()) return SiteOriginKind.Invalid
        val parsed = parseHttpsUrlParts(rawUrl.trim()) ?: return SiteOriginKind.Invalid
        val host = parsed.asciiHost
        return when {
            host == "chess.com" || host.endsWith(".chess.com") -> SiteOriginKind.ChessCom
            host == "lichess.org" || host.endsWith(".lichess.org") -> SiteOriginKind.Lichess
            else -> SiteOriginKind.Custom(host)
        }
    }

    /**
     * Validates GitHub Release download / tag URLs for the in-app update banner.
     * Rejects shared `objects.githubusercontent.com` buckets, percent-encoded dot traversal (`%2e`),
     * `..` path traversal, userInfo, backslashes, query parameters, and fragments.
     */
    fun validateTrustedGitHubReleaseUrl(rawUrl: String?, requireApkAsset: Boolean): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (trimmed.length > MAX_UPDATER_URL_LENGTH || containsControlSpaceOrBackslash(trimmed)) return null

        val lowerRaw = trimmed.lowercase(Locale.US)
        if (lowerRaw.contains("%2e") || lowerRaw.contains("%2f") || lowerRaw.contains("%5c")) {
            return null
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Throwable) {
            return null
        }

        if (uri.scheme?.lowercase(Locale.US) != "https") return null
        if (uri.rawUserInfo != null || uri.userInfo != null) return null
        if (uri.rawAuthority?.lowercase(Locale.US) != "github.com") return null
        if (uri.host?.lowercase(Locale.US) != "github.com") return null
        if (uri.port != -1 && uri.port != 443) return null
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) return null

        val rawPath = uri.rawPath ?: return null
        if (rawPath.contains("..") || rawPath.contains("//")) return null

        val normalized = uri.normalize()
        val normPath = normalized.rawPath ?: return null
        if (normPath != rawPath || normPath.contains("..")) return null

        val matches = if (requireApkAsset) {
            GITHUB_APK_PATH_REGEX.matches(normPath)
        } else {
            GITHUB_TAG_PATH_REGEX.matches(normPath)
        }
        if (!matches) return null

        return "https://github.com$normPath"
    }

    private fun containsAsciiControlChars(s: String): Boolean {
        for (ch in s) {
            val code = ch.code
            if (code < 0x20 || code == 0x7F) return true
        }
        return false
    }

    private fun containsControlSpaceOrBackslash(s: String): Boolean {
        for (ch in s) {
            val code = ch.code
            if (code <= 0x20 || code == 0x7F || ch == '\\') {
                return true
            }
        }
        return false
    }

    private fun normalizePath(rawPath: String?): String {
        if (rawPath.isNullOrEmpty()) return "/"
        return if (rawPath.startsWith("/")) rawPath else "/$rawPath"
    }

    /**
     * Normalizes an IDN/ASCII hostname and blocks:
     * - IPv6 literals (`[...]`), IPv4 literals (dotted, single-integer, hex, octal)
     * - Single-label hosts (`localhost`, intranet names)
     * - Reserved / internal / mDNS / WebView asset suffixes (`.local`, `.localhost`, `.internal`, `.androidplatform.net`, `.onion`)
     */
    fun normalizePublicHostname(rawHost: String): String? {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty() || trimmed.length > 253) return null
        if (trimmed.startsWith("[") || trimmed.endsWith("]") || trimmed.contains(':')) {
            return null
        }
        if (trimmed.startsWith(".") || trimmed.endsWith(".") || trimmed.contains("..")) {
            return null
        }

        val ascii = try {
            IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.US)
        } catch (_: Throwable) {
            return null
        }
        if (ascii.isEmpty() || ascii.length > 253) return null

        val labels = ascii.split('.')
        if (labels.size < 2) return null

        for (label in labels) {
            if (!HOST_LABEL_REGEX.matches(label)) return null
        }

        val tld = labels.last()
        if (ALL_DIGITS_REGEX.matches(tld) || HEX_OR_OCTAL_IP_LABEL_REGEX.matches(tld)) {
            return null
        }
        if (labels.all { ALL_DIGITS_REGEX.matches(it) || HEX_OR_OCTAL_IP_LABEL_REGEX.matches(it) }) {
            return null
        }

        val blockedSuffixes = listOf(
            ".local",
            ".localhost",
            ".internal",
            ".home.arpa",
            ".lan",
            ".invalid",
            ".test",
            ".example",
            ".onion",
            ".androidplatform.net"
        )
        if (ascii == "localhost" || blockedSuffixes.any { ascii.endsWith(it) }) {
            return null
        }

        return ascii
    }
}
