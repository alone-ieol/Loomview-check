package com.loomview.app.util

import android.net.Uri
import com.loomview.app.BuildConfig
import java.net.URLDecoder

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
 *  - Sub-resources: data:/blob:/about: always; http/https/ws/wss only when ALLOW_REMOTE_CONTENT is set at
 *    build time; content:// only if it is the loaded document itself; everything else (file:, ftp:, ...)
 *    is blocked.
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

    /** Whether a sub-resource request may proceed. */
    fun isAllowedSubresource(target: String, document: String?): Boolean =
        when (schemeOf(target)) {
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
        return try {
            URLDecoder.decode(base, "UTF-8")
        } catch (_: IllegalArgumentException) {
            base // malformed percent-encoding: fall back to the raw string
        }
    }
}
