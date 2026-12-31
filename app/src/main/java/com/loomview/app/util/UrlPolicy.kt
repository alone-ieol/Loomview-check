package com.loomview.app.util

import android.net.Uri
import com.loomview.app.BuildConfig

/**
 * Single place that decides which URLs Loomview's WebView may load.
 *
 * Loomview renders untrusted HTML/JS. The HTML file itself is trusted to do *anything a web page can do
 * offline*, but it must not be able to (a) pull in remote content, (b) navigate the user's wallpaper or
 * viewer somewhere else, or (c) reach other documents/files the app happens to have access to.
 *
 * Rules:
 *  - Document source: only SAF-style content:// URIs. Never http(s), file://, javascript:, intent://, ...
 *    (ViewerActivity is exported, so explicit intents from any app reach it.)
 *  - Top-level navigation: only the loaded document itself (ignoring query/fragment) or about:blank.
 *  - Sub-resources: data:/blob:/about: always; the virtual asset origin
 *    (https://assets.loomview.local/, answered locally from a user-linked
 *    folder tree, never the network); http/https/ws/wss only when
 *    ALLOW_REMOTE_CONTENT is set at build time; content:// only if it is the
 *    loaded document itself; everything else (file:, ftp:, ...) is blocked.
 *    Navigation to the asset origin stays blocked: it is sub-resources only.
 *
 * Limits: shouldInterceptRequest does not see WebSocket/WebRTC traffic, and it is not guaranteed to be
 * invoked for every content:// request. The hard guarantee for "no network" is the missing INTERNET
 * permission in release builds; this policy is defense in depth.
 */
object UrlPolicy {

    /** True only for content:// URIs that name an authority (a real content provider). */
    fun isAllowedSource(uri: Uri?): Boolean =
        uri != null && isAllowedSource(uri.scheme, uri.authority)

    internal fun isAllowedSource(scheme: String?, authority: String?): Boolean =
        scheme.equals("content", ignoreCase = true) && !authority.isNullOrBlank()

    /** Top-level navigation target: the document itself (query/fragment ignored) or an about: page. */
    fun isAllowedNavigation(target: String, document: String?): Boolean {
        if (schemeOf(target) == "about") return true // about:blank, about:srcdoc
        if (document == null) return false
        return sameDocument(target, document)
    }

    /**
     * Whether a main-frame request seen by shouldInterceptRequest may proceed. This is the
     * second layer behind shouldOverrideUrlLoading, which Android does not call for POST
     * navigations: a form POST must not be able to leave the loaded document either.
     * Remote targets stay blocked even when ALLOW_REMOTE_CONTENT is set — that flag only
     * relaxes sub-resources, never top-level navigation.
     */
    fun isAllowedMainFrameRequest(target: String, document: String?): Boolean =
        isAllowedNavigation(target, document)

    /** Whether a sub-resource request may proceed. */
    fun isAllowedSubresource(target: String, document: String?): Boolean =
        if (AssetOrigin.isAssetUrl(target)) {
            true
        } else when (schemeOf(target)) {
            "data", "blob", "about" -> true
            "http", "https", "ws", "wss" -> BuildConfig.ALLOW_REMOTE_CONTENT
            "content" -> document != null && sameDocument(target, document)
            else -> false // file, ftp, intent, javascript, unknown, malformed
        }

    internal fun sameDocument(a: String, b: String): Boolean = normalize(a) == normalize(b)

    /** RFC 3986 scheme, lower-cased; null if the string has no valid scheme. */
    internal fun schemeOf(url: String): String? {
        val idx = url.indexOf(':')
        if (idx <= 0) return null
        val scheme = url.substring(0, idx)
        if (!scheme[0].isLetter()) return null
        if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
        return scheme.lowercase()
    }

    /**
     * Compares documents tolerantly: SAF URIs contain percent-encoded characters (e.g. %3A, %2F) and the
     * WebView may hand back a differently-encoded but equivalent form, so both sides are decoded.
     */
    internal fun normalize(url: String): String {
        val cut = url.indexOfAny(charArrayOf('?', '#'))
        val base = if (cut >= 0) url.substring(0, cut) else url
        return percentDecode(base) ?: base // malformed percent-encoding: fall back to the raw string
    }
}

/**
 * Percent-decodes [value] as UTF-8 without treating '+' as a space (unlike
 * java.net.URLDecoder, which is for form encoding and would conflate
 * "a b.html" with "a+b.html"). Returns null on malformed percent-encoding.
 * Pure JVM so UrlPolicy stays unit-testable without android.net.Uri.
 */
internal fun percentDecode(value: String): String? {
    if ('%' !in value) return value
    val bytes = java.io.ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%') {
            if (i + 2 >= value.length) return null
            val hi = Character.digit(value[i + 1], 16)
            val lo = Character.digit(value[i + 2], 16)
            if (hi < 0 || lo < 0) return null
            bytes.write(hi shl 4 or lo)
            i += 3
        } else {
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}
