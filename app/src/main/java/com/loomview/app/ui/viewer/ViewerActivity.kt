package com.loomview.app.ui.viewer

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.collectAsState
import com.loomview.app.data.datastore.AppLanguage
import com.loomview.app.data.datastore.AppTheme
import com.loomview.app.data.datastore.SettingsDataStore
import com.loomview.app.ui.theme.LoomviewTheme
import com.loomview.app.R
import com.loomview.app.util.UrlPolicy
import com.loomview.app.util.WebViewWatchdog
import com.loomview.app.util.applyLoomviewBaseSettings
import com.loomview.app.util.loadLoomviewDocument
import com.loomview.app.util.setAssetTreeUri
import kotlinx.coroutines.launch
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 通用 HTML 檢視器。
 *
 * 【重要架構決策】WebView 不透過 Compose 的 AndroidView 建立，而是用傳統
 * View 系統（FrameLayout.addView）直接承載。
 *
 * 背景：實測證實 Compose 的 AndroidView 包裝 WebView 時，在特定裝置
 * （Qualcomm Adreno GPU 驅動）上會導致 WebView 內部的合成管線初始化失敗
 * （症狀：AdrenoVK-0 "Shader compilation failed" / "Pipeline create failed"，
 * 畫面呈現全黑，即使該 HTML 在系統瀏覽器如 Chrome/Brave 上能正常顯示）。
 * 純 `setContentView(WebView)`（不經過 Compose）與純 Compose UI（不含 WebView）
 * 兩者個別測試都正常，唯獨兩者疊加（AndroidView 包 WebView）才會觸發問題 ——
 * 這是 Compose 的 AndroidViewHolder 橋接層與 WebView 原生合成器之間的初始化
 * 時序衝突，屬於框架層級的相容性問題，不是我們的 WebView 設定或 HTML 內容的問題。
 *
 * 因此這裡採用「WebView 用傳統 View 系統承載，其餘 UI（工具列/選單/BottomSheet）
 * 用 ComposeView 疊加在上層」的混合架構：ComposeView 本身不包 WebView，
 * 不會觸發同樣的合成管線衝突，同時保留原本規劃的完整 Compose UI。
 *
 * 【觸控事件轉發】ComposeView 疊在 WebView 上方，Android 預設會讓上層 View
 * 攔截所有觸控事件，導致工具列淡出後使用者點擊畫面完全無法穿透給下方的
 * WebView（也就摸不到 HTML 內部的互動邏輯）。這裡自訂一個 FrameLayout 子類別
 * 覆寫 dispatchTouchEvent：工具列隱藏時，直接把觸控事件轉發給 WebView 處理
 * （同時喚回工具列），工具列顯示時維持標準分派流程，讓使用者能點擊按鈕。
 */
@AndroidEntryPoint
class ViewerActivity : ComponentActivity() {

    private val viewModel: ViewerViewModel by viewModels()
    private val setWallpaperViewModel: SetWallpaperViewModel by viewModels()
    private lateinit var webView: WebView
    private var loadedUriString: String? = null

    /** Set once the WebView has been destroyed (renderer crash or onDestroy); it must not be touched after. */
    private var webViewDestroyed = false

    private fun webViewUsable(): Boolean = ::webView.isInitialized && !webViewDestroyed

    /** True once the user asked to leave; a second back press then closes immediately. */
    private var closing = false

    /**
     * Closes the viewer when the page stops answering (endless loop). Without it the renderer stays
     * alive, so onRenderProcessGone never fires and the viewer would sit on a black screen.
     */
    private val watchdog = WebViewWatchdog(
        webViewProvider = { if (webViewUsable()) webView else null },
        isActive = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
        onHung = { handleRendererGone() },
    )

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    @Inject
    lateinit var thumbnailGenerator: com.loomview.app.util.ThumbnailGenerator

    /** Asset folder links (htmlUri -> treeUri), kept current from DataStore. */
    private var assetLinks: Map<String, String> = emptyMap()

    /** Tree URI currently applied to the WebView client, to detect changes. */
    private var appliedAssetTreeUri: String? = null

    private var assetFolderLinkedState by mutableStateOf(false)

    private val assetFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        val htmlUri = loadedUriString
        if (treeUri != null && htmlUri != null) {
            val persisted = try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                true
            } catch (_: SecurityException) {
                false
            }
            if (persisted) {
                lifecycleScope.launch {
                    settingsDataStore.setAssetFolderLink(htmlUri, treeUri.toString())
                    Toast.makeText(this@ViewerActivity, R.string.toast_asset_folder_linked, Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, R.string.error_permission_lost, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Pending <input type=file> callback; answered by the picker result. */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val uris = if (result.resultCode == RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        } else {
            null
        }
        fileChooserCallback?.onReceiveValue(uris)
        fileChooserCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        var toolbarVisibleState by mutableStateOf(true)

        webView = WebView(this).apply {
            applyLoomviewBaseSettings(
                isWallpaperMode = false,
                onRendererGone = { _, _ -> handleRendererGone() },
                onShowFileChooser = { callback, params -> showFileChooser(callback, params) },
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val rootLayout = object : FrameLayout(this) {
            // C-1: decide the touch target at ACTION_DOWN and keep it until the
            // finger lifts; showing the toolbar on DOWN must not steal MOVE/UP.
            private var forwardingToWebView = false
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    forwardingToWebView = !toolbarVisibleState
                }
                if (forwardingToWebView) {
                    // 工具列已隱藏：把事件轉發給 WebView 自己處理，
                    // 對任何 HTML 的觸控互動能力完整保留，不經過 Compose 這層。
                    // 手指按下的瞬間同時喚回工具列。
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        toolbarVisibleState = true
                    }
                    val handled = webViewUsable() && webView.dispatchTouchEvent(ev)
                    if (ev.actionMasked == MotionEvent.ACTION_UP ||
                        ev.actionMasked == MotionEvent.ACTION_CANCEL
                    ) {
                        forwardingToWebView = false
                    }
                    return handled
                }
                // 工具列顯示中：交還標準分派流程，讓使用者能點擊工具列按鈕，
                // 或點擊工具列以外的區域讓事件穿透到 WebView（標準 ViewGroup 行為）。
                return super.dispatchTouchEvent(ev)
            }
        }

        rootLayout.addView(webView)

        // 工具列、選單、BottomSheet 等純 UI（不含 WebView）疊加在上層，
        // 用一般的 ComposeView 承載，不會觸發 AndroidView 包 WebView 的問題，
        // 因為這個 ComposeView 內部完全沒有嵌入任何傳統 View 系統元件。
        val overlayComposeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP,
            )
            setContent {
                val appTheme by settingsDataStore.appTheme.collectAsState(initial = AppTheme.SYSTEM)
                val appLanguage by settingsDataStore.appLanguage.collectAsState(initial = AppLanguage.SYSTEM)
                val state by viewModel.state.collectAsStateWithLifecycle()
                LoomviewTheme(appTheme = appTheme, appLanguage = appLanguage) {
                    ViewerOverlay(
                        state = state,
                        toolbarVisible = toolbarVisibleState,
                        onToolbarTimeout = { toolbarVisibleState = false },
                        onBack = { onBackPressedDispatcher.onBackPressed() },
                        onToggleFavorite = viewModel::toggleFavorite,
                        onApplyWallpaper = setWallpaperViewModel::applyAsWallpaper,
                        assetFolderLinked = assetFolderLinkedState,
                        onLinkAssetFolder = { assetFolderLauncher.launch(null) },
                        onUnlinkAssetFolder = {
                            loadedUriString?.let { htmlUri ->
                                lifecycleScope.launch {
                                    settingsDataStore.removeAssetFolderLink(htmlUri)
                                    Toast.makeText(this@ViewerActivity, R.string.toast_asset_folder_unlinked, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    )
                }
            }
        }
        rootLayout.addView(overlayComposeView)

        setContentView(rootLayout)

        lifecycleScope.launch {
            settingsDataStore.assetFolderLinks.collect { links ->
                assetLinks = links
                applyAssetTree(reloadIfChanged = true)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Second press while the thumbnail is still being taken: leave right now.
                if (closing) {
                    finish()
                    return
                }
                val currentUri = viewModel.state.value.uri
                if (currentUri != null && webViewUsable()) {
                    closing = true
                    // 隱藏 Compose UI（三個點等），確保截圖時只拍到純淨的 HTML/WebGL 畫面
                    overlayComposeView.visibility = android.view.View.INVISIBLE
                    // Safety net: leaving the viewer must never depend on the thumbnail capture finishing
                    // (a stuck page or a PixelCopy that never reports back would otherwise trap the user).
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (!isFinishing) finish()
                    }, CLOSE_TIMEOUT_MS)
                    // 給 UI 一點時間套用隱藏狀態
                    overlayComposeView.post {
                        thumbnailGenerator.captureFromActiveWebView(currentUri, webView, window) { path ->
                            if (path != null) {
                                viewModel.updateThumbnailPath(path)
                            }
                            runOnUiThread { if (!isFinishing) finish() }
                        }
                    }
                } else {
                    finish()
                }
            }
        })

        handleIncomingIntent(intent)
        watchdog.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (webViewUsable()) webView.onResume()
    }

    override fun onPause() {
        super.onPause()
        if (webViewUsable()) webView.onPause()
    }

    override fun onRestart() {
        super.onRestart()
        // 當使用者從設定桌布畫面或其他 App 返回時，強制重新載入。
        // 這能確保背景被系統回收的 WebGL Context 或資源能被正常恢復，避免畫面卡在載入狀態。
        if (webViewUsable()) webView.reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        watchdog.stop()
        if (webViewUsable()) {
            webViewDestroyed = true
            webView.destroy()
        }
    }

    /**
     * The renderer process died (crash, or killed for using too much memory — an untrusted page can
     * cause either). The WebView is unusable at this point and, because the client returned true from
     * onRenderProcessGone, we are required to destroy it ourselves. Close the viewer instead of crashing.
     */
    private fun handleRendererGone() {
        if (webViewDestroyed) return
        webViewDestroyed = true
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        Toast.makeText(this, R.string.error_renderer_crashed, Toast.LENGTH_LONG).show()
        finish()
    }

    /**
     * 從三種可能的來源情境取出檔案 Uri，載入一次後記錄，避免重複 loadUrl
     * 同一個 content:// Uri（會導致底層 provider 讀取 session 被重複消耗）。
     */
    private fun showFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams,
    ): Boolean {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = callback
        // Use the intent WebView itself builds: it carries the accept types
        // and multiple-selection flag, and parseResult reads the picked
        // document(s) back in the form the page expects.
        return try {
            fileChooserLauncher.launch(params.createIntent())
            true
        } catch (_: Exception) {
            fileChooserCallback = null
            false
        }
    }

    /**
     * Applies the asset tree linked to the current document (if any) to the
     * WebView client. When the link changes under an already-loaded document
     * (link/unlink in the menu, or the stored map arriving after load), the
     * page is reloaded so its asset requests see the new state.
     */
    private fun applyAssetTree(reloadIfChanged: Boolean) {
        val treeUri = loadedUriString?.let { assetLinks[it] }
        assetFolderLinkedState = treeUri != null
        if (treeUri == appliedAssetTreeUri) return
        appliedAssetTreeUri = treeUri
        if (webViewUsable()) {
            webView.setAssetTreeUri(treeUri?.let { Uri.parse(it) })
            if (reloadIfChanged && loadedUriString != null) webView.reload()
        }
    }

    private fun handleIncomingIntent(intent: Intent) {
        if (webViewDestroyed) return

        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> intent.parcelableExtraCompat(Intent.EXTRA_STREAM)
            else -> intent.data ?: intent.parcelableExtraCompat(EXTRA_HTML_URI)
        }

        // SECURITY: this activity is exported, so *explicit* intents from any app reach it and the
        // manifest intent filters do not protect us. Only content:// documents are ever loaded
        // (see UrlPolicy); https://, file://, javascript:, intent:// ... are refused. Validation happens
        // before anything is recorded in the database or handed to the WebView.
        if (uri != null && !UrlPolicy.isAllowedSource(uri)) {
            Toast.makeText(this, R.string.error_unsupported_source, Toast.LENGTH_SHORT).show()
            // Nothing legitimate is open yet -> close; otherwise keep showing the current document.
            if (loadedUriString == null) finish()
            return
        }

        val grantedPersistable =
            (intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0

        uri?.let { resolvedUri ->
            viewModel.loadFile(resolvedUri, grantedPersistable)
            if (resolvedUri.toString() != loadedUriString) {
                loadedUriString = resolvedUri.toString()
                applyAssetTree(reloadIfChanged = false)
                webView.loadLoomviewDocument(resolvedUri)
            }
        }
    }

    companion object {
        const val EXTRA_HTML_URI = "com.loomview.app.EXTRA_HTML_URI"

        /** Upper bound for "back" -> viewer closed, however long the thumbnail capture takes. */
        private const val CLOSE_TIMEOUT_MS = 2_000L
    }
}

/**
 * Intent.getParcelableExtra(String) 在 API 33 起被標記為 deprecated，
 * 型別安全版本 getParcelableExtra(String, Class<T>) 要求 API 33+。
 * App 的 minSdk 是 26，仍需支援舊版本，因此依系統版本分流：
 * Android 13+ 用新的型別安全 API，較舊版本使用舊版 API（明確 suppress，
 * 因為在 minSdk 範圍內沒有更好的替代方案）。
 */
private inline fun <reified T : android.os.Parcelable> Intent.parcelableExtraCompat(name: String): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(name, T::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(name)
    }
