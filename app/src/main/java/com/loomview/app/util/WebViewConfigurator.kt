package com.loomview.app.util

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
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
import com.loomview.app.BuildConfig
import java.io.ByteArrayInputStream

private const val TAG = "LoomviewWebView"

/** Logs only in debug builds, and never logs URLs (content:// URIs carry file names / document ids). */
private fun debugLog(message: String) {
    if (BuildConfig.DEBUG) Log.d(TAG, message)
}

/**
 * WebViewClient shared by the Viewer and the wallpaper engine.
 *
 * It enforces [UrlPolicy] (navigation + sub-resources), and recovers from renderer crashes instead of
 * letting an untrusted page take the whole app / wallpaper service down.
 *
 * Use [loadLoomviewDocument] to load the HTML file so that [documentUrl] is kept in sync.
 */
class LoomviewWebViewClient(
    private val onPageFinishedHook: ((WebView) -> Unit)? = null,
    private val onRendererGone: ((WebView, Boolean) -> Unit)? = null,
) : WebViewClient() {

    /** The document currently allowed to be shown. Read from the IO thread in shouldInterceptRequest. */
    @Volatile
    var documentUrl: String? = null

    /**
     * SAF tree linked to [documentUrl] by the user, or null. Asset-origin
     * sub-resources are served from this tree only; null answers 404.
     * Read from the IO thread in shouldInterceptRequest.
     */
    @Volatile
    var assetTreeUri: Uri? = null

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        debugLog("onPageStarted")
    }

    override fun onPageFinished(view: WebView, url: String) {
        debugLog("onPageFinished")
        onPageFinishedHook?.invoke(view)
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) {
        debugLog("onReceivedError: code=${error.errorCode} mainFrame=${request.isForMainFrame}")
    }

    /**
     * Blocks top-level navigation away from the loaded document (no URL bar => spoofing risk).
     * This callback also fires for iframe navigations; those are treated like sub-resources so that
     * legitimate local patterns (data:/about:srcdoc iframes) keep working while remote or file://
     * frames are refused.
     */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        val allowed = if (request.isForMainFrame) {
            UrlPolicy.isAllowedNavigation(url, documentUrl)
        } else {
            UrlPolicy.isAllowedSubresource(url, documentUrl)
        }
        if (!allowed) debugLog("blocked navigation: scheme=${request.url.scheme} mainFrame=${request.isForMainFrame}")
        return !allowed
    }

    /**
     * Blocks requests that UrlPolicy does not allow. Sub-resources are judged by
     * [UrlPolicy.isAllowedSubresource]; main-frame requests by
     * [UrlPolicy.isAllowedMainFrameRequest]. The main frame must be judged here too because
     * Android does not call [shouldOverrideUrlLoading] for POST navigations, so an
     * auto-submitted form could otherwise leave the loaded document (remote site, or another
     * content:// document) without any check. The legitimate document load passes because
     * [loadLoomviewDocument] records [documentUrl] before loading and UrlPolicy compares
     * documents tolerantly across percent-encoding differences.
     *
     * A blocked main-frame navigation answers 204 No Content, which keeps the
     * current document displayed instead of committing an error page.
     */
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        val url = request.url.toString()
        if (request.isForMainFrame) {
            if (UrlPolicy.isAllowedMainFrameRequest(url, documentUrl)) return null
            debugLog("blocked main-frame request: scheme=${request.url.scheme} method=${request.method}")
            // 204 keeps the current document displayed (run #13: a 403 turned
            // into an error page and the restore reload lost the race).
            return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        // Asset origin: always answered locally (tree file or 404), never
        // passed through to the network stack.
        if (AssetOrigin.isAssetUrl(url)) return AssetFolderServer.serve(view.context.contentResolver, assetTreeUri, url)
        if (UrlPolicy.isAllowedSubresource(url, documentUrl)) return null
        debugLog("blocked subresource: scheme=${request.url.scheme}")
        return blockedResponse()
    }

    private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Blocked",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )


    /**
     * Returning true means the app handles the crash itself; per the WebView contract the callback must
     * then destroy this WebView. Callers (Viewer / wallpaper engine) do that in [onRendererGone].
     * Without a handler we return false, i.e. the platform's default behaviour.
     */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        Log.e(TAG, "renderer process gone (crashed=${detail.didCrash()})")
        val handler = onRendererGone ?: return false
        handler(view, detail.didCrash())
        return true
    }
}

/**
 * Viewer 與 Wallpaper 共用的 WebView 基礎設定。
 *
 * 這裡刻意保持「通用容器」的設定 —— 開啟 JS、允許各種常見的網頁能力，
 * 不針對任何特定 HTML 的格式或依賴做開關判斷。任何 .html 檔案，
 * 不管是純靜態頁面還是使用 WebGL/Canvas 的動態內容，套用的都是同一套設定。
 *
 * SECURITY NOTE (changes from the original version):
 *  - allowFileAccess = false. Documents are only ever loaded from content:// (UrlPolicy), so the
 *    file:// stack is not needed, and keeping it enabled let a page browse the app's private directory.
 *  - allowContentAccess stays true because the main document itself is a content:// URI; turning it off
 *    may stop the document from loading at all. Cross-document access is restricted via UrlPolicy
 *    instead (navigation + sub-resource filtering).
 *  - Mixed content is never allowed, camera/microphone/geolocation requests are explicitly denied.
 */
@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
fun WebView.applyLoomviewBaseSettings(
    isWallpaperMode: Boolean,
    onPageFinished: ((WebView) -> Unit)? = null,
    onRendererGone: ((WebView, Boolean) -> Unit)? = null,
    onShowFileChooser: ((ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean)? = null,
) {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = true
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        setGeolocationEnabled(false)
        loadWithOverviewMode = true
        useWideViewPort = true
        // Product decision kept as-is: wallpapers with media need autoplay. Note this also lets a page
        // start audio without a gesture; revisit if audible autoplay becomes a concern.
        mediaPlaybackRequiresUserGesture = false
        cacheMode = WebSettings.LOAD_DEFAULT
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    }

    // 【已解決】先前懷疑的 GPU 合成崩潰（AdrenoVK-0 "Shader compilation failed"）
    // 實際根因是 Compose 的 AndroidView 包裝 WebView 導致的合成管線初始化衝突，
    // 不是 GPU 合成本身的問題 —— 詳見 ViewerActivity 的架構說明。
    // WebView 現在改由傳統 View 系統直接承載（FrameLayout.addView），
    // 不再需要強制退回軟體渲染，讓 WebView 使用其預設的硬體加速合成即可。

    if (isWallpaperMode) {
        // 透明背景只在桌布模式需要 —— 目的是跟系統桌布合成時避免不自然的邊框閃爍。
        // 在 Viewer 模式套用透明背景會讓沒有明確設定 alpha:false 的 WebGL context
        // 疊加在畫面下方的黑色容器背景上，呈現「看似黑屏、實則沒有正確合成」的假象。
        // Viewer 模式維持不透明背景，跟一般瀏覽器行為一致。
        setBackgroundColor(android.graphics.Color.TRANSPARENT)

        // 桌布模式：容器層級不轉發輸入事件 —— 見 ViewerActivity / LoomviewWallpaperService 說明。
        // 這裡不做任何跟內容有關的判斷，純粹是輸入事件轉發與否的開關。
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
    } else {
        setBackgroundColor(android.graphics.Color.BLACK)
    }

    webViewClient = LoomviewWebViewClient(
        onPageFinishedHook = onPageFinished,
        onRendererGone = onRendererGone,
    )
    webChromeClient = object : WebChromeClient() {
        // 把 HTML 內部的 console.log/warn/error 轉發到 Logcat（tag: LoomviewWebConsole）。
        // Debug builds only: page output can contain anything the page (or user data it shows) prints.
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            if (BuildConfig.DEBUG) {
                Log.d(
                    "LoomviewWebConsole",
                    "${message.message()} [line ${message.lineNumber()}]",
                )
            }
            return true
        }

        // Explicit deny (this is also the default when the app lacks the Android permission, but an
        // explicit refusal keeps it that way if camera/mic permissions are ever added to the manifest).
        // JS dialogs are suppressed (N-1): showing them blocks the page main
        // thread, which either traps the user in an alert loop or forces the
        // watchdog to pause (and a stuck pause disables hang detection).
        // Answer immediately instead: alert/beforeunload confirm, confirm/
        // prompt cancel. A wallpaper has no user to answer anyway.
        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsPrompt(
            view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult,
        ): Boolean {
            result.cancel()
            return true
        }

        override fun onJsBeforeUnload(
            view: WebView, url: String, message: String, result: JsResult,
        ): Boolean {
            result.confirm()
            return true
        }

        // <input type=file>: only the viewer supplies a handler (user picks
        // the file in the system picker; the page receives only what was
        // picked). Wallpaper mode has no handler, so the chooser is refused.
        override fun onShowFileChooser(
            view: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean = onShowFileChooser?.invoke(filePathCallback, fileChooserParams) ?: false

        override fun onPermissionRequest(request: PermissionRequest) {
            request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String,
            callback: GeolocationPermissions.Callback,
        ) {
            callback.invoke(origin, false, false)
        }

        override fun getDefaultVideoPoster(): Bitmap? {
            // Android WebView 預設會為沒有 poster 屬性的 <video> 標籤顯示一個巨大的播放按鈕（白色三角形）。
            // 為了避免在桌布預覽或載入期間出現這個巨大三角形，我們回傳一個 1x1 的透明 Bitmap 來隱藏它。
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }
    }
}

/**
 * Loads [uri] as the document of this WebView, after checking it against [UrlPolicy.isAllowedSource].
 * Returns false (and loads nothing) for anything that is not a content:// URI.
 */
/** Links (or unlinks, with null) the asset folder tree served to this WebView's document. */
fun WebView.setAssetTreeUri(treeUri: Uri?) {
    (webViewClient as? LoomviewWebViewClient)?.assetTreeUri = treeUri
}

fun WebView.loadLoomviewDocument(uri: Uri): Boolean {
    if (!UrlPolicy.isAllowedSource(uri)) return false
    val url = uri.toString()
    (webViewClient as? LoomviewWebViewClient)?.documentUrl = url
    loadUrl(url)
    return true
}
