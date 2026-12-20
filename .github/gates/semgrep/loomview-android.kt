package test

import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.WebView
import java.net.URLDecoder

class Cases {

    // ---- loomview-intent-uri-read-without-validation ----
    fun intentBad(intent: Intent, webView: WebView) {
        // ruleid: loomview-intent-uri-read-without-validation
        val uri = intent.data
        webView.loadLoomviewDocument(uri)
    }

    fun intentBadWhenAndLet(intent: Intent, webView: WebView) {
        val uri: Uri? = when (intent.action) {
            // ruleid: loomview-intent-uri-read-without-validation
            Intent.ACTION_VIEW -> intent.data
            // ruleid: loomview-intent-uri-read-without-validation
            Intent.ACTION_SEND -> intent.parcelableExtraCompat(Intent.EXTRA_STREAM)
            else -> null
        }
        uri?.let { resolved -> webView.loadLoomviewDocument(resolved) }
    }

    fun intentGood(intent: Intent, webView: WebView) {
        // ok: loomview-intent-uri-read-without-validation
        val uri = intent.data
        if (uri != null && !UrlPolicy.isAllowedSource(uri)) {
            return
        }
        uri?.let { resolved -> webView.loadLoomviewDocument(resolved) }
    }

    fun intentGoodWhen(intent: Intent, webView: WebView) {
        val uri: Uri? = when (intent.action) {
            // ok: loomview-intent-uri-read-without-validation
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null && !UrlPolicy.isAllowedSource(uri)) return
        uri?.let { resolved -> webView.loadLoomviewDocument(resolved) }
    }

    // ---- loomview-webview-forbidden-setting ----
    fun settings(webView: WebView) {
        webView.settings.apply {
            // ruleid: loomview-webview-forbidden-setting
            allowFileAccess = true
            // ok: loomview-webview-forbidden-setting
            allowFileAccess = false
            // ruleid: loomview-webview-forbidden-setting
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // ok: loomview-webview-forbidden-setting
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        // ruleid: loomview-webview-forbidden-setting
        webView.settings.setAllowUniversalAccessFromFileURLs(true)
        // ruleid: loomview-webview-accepted-tradeoff
        webView.settings.setAllowContentAccess(true)
    }

    // ---- loomview-webview-accepted-tradeoff ----
    fun tradeoffs(webView: WebView) {
        webView.settings.apply {
            // ruleid: loomview-webview-accepted-tradeoff
            allowContentAccess = true
            // ruleid: loomview-webview-accepted-tradeoff
            mediaPlaybackRequiresUserGesture = false
            // ok: loomview-webview-accepted-tradeoff
            mediaPlaybackRequiresUserGesture = true
        }
    }

    // ---- loomview-evaluatejavascript-nonliteral ----
    fun js(webView: WebView, fps: Int, pageText: String) {
        // ok: loomview-evaluatejavascript-nonliteral
        webView.evaluateJavascript("1", null)
        // ruleid: loomview-evaluatejavascript-nonliteral
        webView.evaluateJavascript(buildFpsCapScript(fps), null)
        // ruleid: loomview-evaluatejavascript-nonliteral
        webView.evaluateJavascript("window.x = '" + pageText + "'", null)
    }

    // セーフコール（?.）形式。実コードの LoomviewLiveWallpaper はこの形で呼んでいる
    fun jsSafeCall(webView: WebView?, fps: Int) {
        // ruleid: loomview-evaluatejavascript-nonliteral
        webView?.evaluateJavascript(buildFpsCapScript(fps), null)
        // ok: loomview-evaluatejavascript-nonliteral
        webView?.evaluateJavascript("1", null)
    }

    // ---- loomview-log-outside-debug-guard / loomview-printstacktrace ----
    fun logs(e: Exception, message: String) {
        // ruleid: loomview-log-outside-debug-guard
        Log.e("T", "renderer gone")
        if (BuildConfig.DEBUG) Log.d("T", message)
        if (BuildConfig.DEBUG) {
            // ok: loomview-log-outside-debug-guard
            Log.d("T", message)
        }
        // ruleid: loomview-printstacktrace
        e.printStackTrace()
    }

    // ---- loomview-urldecoder-plus-semantics ----
    fun decode(s: String) {
        // ruleid: loomview-urldecoder-plus-semantics
        val a = URLDecoder.decode(s, "UTF-8")
        // ok: loomview-urldecoder-plus-semantics
        val b = Uri.decode(s)
    }

    // ---- loomview-persist-uri-permission ----
    fun persist(resolver: ContentResolver, uri: Uri) {
        // ruleid: loomview-persist-uri-permission
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    // ---- loomview-allow-remote-flag-outside-policy ----
    fun remote(): Boolean {
        // ruleid: loomview-allow-remote-flag-outside-policy
        return BuildConfig.ALLOW_REMOTE_CONTENT
    }
}
