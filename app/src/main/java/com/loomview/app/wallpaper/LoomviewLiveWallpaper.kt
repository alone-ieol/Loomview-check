package com.loomview.app.wallpaper

import android.app.Presentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import com.loomview.app.BuildConfig
import android.os.BatteryManager
import android.os.Bundle
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.ViewGroup
import android.webkit.WebView
import com.loomview.app.data.datastore.RenderQuality
import com.loomview.app.data.datastore.SettingsDataStore
import com.loomview.app.util.UrlPolicy
import com.loomview.app.util.WebViewWatchdog
import com.loomview.app.util.applyLoomviewBaseSettings
import com.loomview.app.util.buildFpsCapScript
import com.loomview.app.util.loadLoomviewDocument
import com.loomview.app.util.setAssetTreeUri
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 通用 HTML Live Wallpaper 引擎。
 *
 * 核心原則（呼應規劃書 6.1 節）：這裡完全不知道、也不關心目前渲染的 HTML 裡面是什麼。
 * Engine 只做兩件容器層級的事：
 *   1. 不把輸入事件轉發給 WebView（桌布環境本來就拿不到大部分手勢）
 *   2. 螢幕不可見時暫停渲染，可見時恢復
 *
 * 任何跟畫面內容有關的行為（動不動、怎麼動、要不要有 idle 動畫）都是該 HTML 自己的責任。
 */
@AndroidEntryPoint
class LoomviewLiveWallpaper : WallpaperService() {

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    private companion object {
        /**
         * If the renderer dies more than MAX_RENDERER_FAILURES times within RENDERER_FAILURE_WINDOW_MS,
         * the page is not reloaded again: a wallpaper that crashes on load must not become a crash loop.
         */
        const val MAX_RENDERER_FAILURES = 3
        const val RENDERER_FAILURE_WINDOW_MS = 60_000L

        /**
         * A page that hangs is detected only after the watchdog timeout, so hangs are far slower than
         * crashes and would never reach "3 per 60 s". They get their own, longer window: the third hang
         * within 10 minutes leaves the page unloaded.
         */
        const val MAX_HANGS = 2
        const val HANG_WINDOW_MS = 10 * 60_000L

        const val TAG = "LoomviewWallpaper"
    }

    override fun onCreateEngine(): Engine = LoomviewEngine()

    inner class LoomviewEngine : Engine() {

        private var webView: WebView? = null
        // SupervisorJob + handler: one failing settings collector must neither cancel the others nor reach
        // the thread's uncaught-exception handler (which would kill the whole app process).
        private val engineScope = CoroutineScope(
            Dispatchers.Main + SupervisorJob() +
                // Class name only: release logs must not carry exception messages (they can embed URIs).
                CoroutineExceptionHandler { _, t ->
                    Log.e(TAG, "wallpaper settings collector failed: ${t.javaClass.simpleName}")
                },
        )
        private var currentUriString: String? = null
        private var assetLinks: Map<String, String> = emptyMap()
        private var appliedAssetTreeUri: String? = null
        private var isVisibleState = false
        private var renderQuality = RenderQuality.STANDARD
        private var pauseWhenScreenOff = true
        private var downgradeOnLowBattery = true
        private var isScreenOn = true
        private var isBatteryLowAndUnplugged = false
        private var currentScale = 1.0f
        private var currentFpsCap = 30
        private var lastRenderWidth = 0
        private var lastRenderHeight = 0

        private var virtualDisplay: VirtualDisplay? = null
        private var presentation: Presentation? = null
        private var displayManager: DisplayManager? = null

        /**
         * Restarts the page when its renderer stops answering (e.g. an endless loop). Only pings while
         * the page is actually on screen: visible, and attached to a live VirtualDisplay / surface. A
         * hidden, screen-off or detached WebView may legitimately not answer and must never be "timed out".
         */
        private val watchdog = WebViewWatchdog(
            webViewProvider = { webView },
            isActive = { shouldRender() && virtualDisplay != null && surfaceHolder.surface.isValid },
            onHung = {
                Log.e(TAG, "wallpaper page is unresponsive, restarting it")
                handleRendererGone(hung = true)
            },
        )

        private val screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenOn = false
                        updateRenderingState()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        isScreenOn = true
                        updateRenderingState()
                    }
                }
            }
        }

        private val batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL
                    
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    val batteryPct = if (scale > 0) level * 100 / scale.toFloat() else 100f
                    
                    val wasLow = isBatteryLowAndUnplugged
                    isBatteryLowAndUnplugged = !isCharging && batteryPct <= 15f
                    if (wasLow != isBatteryLowAndUnplugged) {
                        updateWebViewScale()
                    }
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)

            displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            this@LoomviewLiveWallpaper.registerReceiver(screenStateReceiver, screenFilter)

            val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            this@LoomviewLiveWallpaper.registerReceiver(batteryReceiver, batteryFilter)

            webView = createWebView()
            watchdog.start()

            // 監聽目前選定的桌布 Uri；使用者之後換了另一份 HTML 檔案時，
            // 桌布會即時跟著更新，不需要重新套用桌布。
            engineScope.launch {
                settingsDataStore.wallpaperUri.collectLatest { uriString ->
                    if (uriString != null && uriString != currentUriString) {
                        val uri = Uri.parse(uriString)
                        // SECURITY: only content:// documents may become the wallpaper. This also refuses
                        // a non-content value that an older version may have stored in DataStore.
                        if (!UrlPolicy.isAllowedSource(uri)) return@collectLatest
                        currentUriString = uriString
                        if (webView == null) {
                            // The previous page was given up on (crash / hang loop) and its WebView torn
                            // down. Choosing a different file starts from a clean slate.
                            rendererFailureTimes.clear()
                            hangTimes.clear()
                            webView = createWebView()
                            watchdog.reset()
                            lastRenderWidth = 0
                            lastRenderHeight = 0
                        }
                        applyAssetTree(reloadIfChanged = false)
                        webView?.loadLoomviewDocument(uri)
                        updateWebViewScale()
                        updateRenderingState()
                    }
                }
            }

            engineScope.launch {
                settingsDataStore.assetFolderLinks.collectLatest { links ->
                    assetLinks = links
                    applyAssetTree(reloadIfChanged = true)
                }
            }
            engineScope.launch {
                settingsDataStore.renderQuality.collectLatest { 
                    renderQuality = it
                    updateWebViewScale()
                }
            }
            engineScope.launch {
                settingsDataStore.pauseWhenScreenOff.collectLatest { 
                    pauseWhenScreenOff = it
                    updateRenderingState()
                }
            }
            engineScope.launch {
                settingsDataStore.downgradeOnLowBattery.collectLatest { 
                    downgradeOnLowBattery = it
                    updateWebViewScale()
                }
            }
            engineScope.launch {
                settingsDataStore.fpsCap.collectLatest { 
                    currentFpsCap = it
                    applyFpsCapToWebView()
                    applySurfaceFrameRate()
                }
            }
        }

        private val rendererFailureTimes = mutableListOf<Long>()
        private val hangTimes = mutableListOf<Long>()

        private fun createWebView(): WebView = WebView(this@LoomviewLiveWallpaper).apply {
            // isWallpaperMode = true：容器不轉發輸入事件，僅此而已 —— 不做任何內容假設。
            applyLoomviewBaseSettings(
                isWallpaperMode = true,
                onPageFinished = { applyFpsCapToWebView() },
                onRendererGone = { _, _ -> handleRendererGone(hung = false) },
            )
            setAssetTreeUri(appliedAssetTreeUri?.let { Uri.parse(it) })
        }

        /**
         * Applies the asset tree linked to the wallpaper document. A changed
         * link reloads the document so asset requests see the new state; a
         * lost permission simply yields 404s from the server, never a crash.
         */
        private fun applyAssetTree(reloadIfChanged: Boolean) {
            val treeUri = currentUriString?.let { assetLinks[it] }
            if (treeUri == appliedAssetTreeUri) {
                webView?.setAssetTreeUri(treeUri?.let { Uri.parse(it) })
                return
            }
            appliedAssetTreeUri = treeUri
            webView?.setAssetTreeUri(treeUri?.let { Uri.parse(it) })
            if (reloadIfChanged) {
                currentUriString?.let { webView?.loadLoomviewDocument(Uri.parse(it)) }
            }
        }

        /**
         * The renderer process died (crash, or killed for using too much memory — an untrusted page can
         * cause either). Tear the dead WebView down (required by the WebView contract once the client
         * returned true), then rebuild it and reload the wallpaper — unless this keeps happening, in
         * which case the page is left unloaded instead of crash-looping the wallpaper service.
         *
         * [hung] = true means the renderer was still alive but stopped answering (see [watchdog]); the
         * WebView is torn down the same way, which also ends the stuck renderer.
         */
        private fun handleRendererGone(hung: Boolean) {
            val now = SystemClock.elapsedRealtime()
            rendererFailureTimes.removeAll { now - it > RENDERER_FAILURE_WINDOW_MS }
            hangTimes.removeAll { now - it > HANG_WINDOW_MS }
            if (hung) hangTimes.add(now) else rendererFailureTimes.add(now)

            // Detach the dead WebView from the presentation window before destroying it.
            releaseVirtualDisplay()
            webView?.let { dead ->
                (dead.parent as? ViewGroup)?.removeView(dead)
                dead.destroy()
            }
            webView = null

            if (rendererFailureTimes.size > MAX_RENDERER_FAILURES || hangTimes.size > MAX_HANGS) return

            val fresh = createWebView()
            webView = fresh
            // A ping that was in flight to the old WebView will never be answered; don't let it count
            // against the new one.
            watchdog.reset()
            currentUriString?.let { fresh.loadLoomviewDocument(Uri.parse(it)) }

            // Force the VirtualDisplay / Presentation to be rebuilt around the new WebView.
            lastRenderWidth = 0
            lastRenderHeight = 0
            updateWebViewScale()
            updateRenderingState()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            isVisibleState = visible
            updateRenderingState()
        }

        private fun shouldRender(): Boolean =
            isVisibleState && (isScreenOn || !pauseWhenScreenOff)

        private fun updateRenderingState() {
            if (shouldRender()) {
                webView?.onResume()
            } else {
                webView?.onPause()
            }
        }

        private fun updateWebViewScale() {
            val effectiveQuality = if (downgradeOnLowBattery && isBatteryLowAndUnplugged) {
                RenderQuality.BATTERY_SAVER
            } else {
                renderQuality
            }
            
            val scale = when (effectiveQuality) {
                RenderQuality.NATIVE -> 1.0f
                RenderQuality.STANDARD -> 0.75f
                RenderQuality.BATTERY_SAVER -> 0.5f
            }
            currentScale = scale
            
            val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            val metrics = android.util.DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            
            // 使用真實螢幕解析度作為基準，不管目前 Surface 被縮放成多少
            val baseWidth = metrics.widthPixels
            val baseHeight = metrics.heightPixels

            val renderWidth = (baseWidth * scale).toInt()
            val renderHeight = (baseHeight * scale).toInt()
            
            // VirtualDisplay 始終維持跟螢幕實體大小一致，只有當旋轉螢幕時才需要重建 VirtualDisplay
            //
            // The size is only remembered once a VirtualDisplay was actually attempted. Remembering it
            // while the surface was not valid yet (settings collectors can run before onSurfaceCreated)
            // made every later onSurfaceChanged look like "unchanged" and left the wallpaper black for
            // good. A missing VirtualDisplay (never built, or creation failed) is retried here as well.
            if (baseWidth > 0 && baseHeight > 0 && webView != null && surfaceHolder.surface.isValid &&
                (baseWidth != lastRenderWidth || baseHeight != lastRenderHeight || virtualDisplay == null)
            ) {
                lastRenderWidth = baseWidth
                lastRenderHeight = baseHeight
                recreateVirtualDisplay(surfaceHolder, baseWidth, baseHeight)
            }
            
            // 利用 View 的 scaleX/Y 搭配較小的 LayoutParams，
            // 讓 WebView 以低解析度渲染，但被 View 系統自動硬體延展到滿版
            webView?.let { wv ->
                val lp = wv.layoutParams ?: android.widget.FrameLayout.LayoutParams(renderWidth, renderHeight)
                lp.width = renderWidth
                lp.height = renderHeight
                wv.layoutParams = lp
                
                wv.pivotX = 0f
                wv.pivotY = 0f
                wv.scaleX = 1.0f / scale
                wv.scaleY = 1.0f / scale
            }
        }

        override fun onSurfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int,
        ) {
            super.onSurfaceChanged(holder, format, width, height)
            updateWebViewScale()
            applySurfaceFrameRate()
        }

        private fun applySurfaceFrameRate() {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                try {
                    if (surfaceHolder.surface.isValid) {
                        surfaceHolder.surface.setFrameRate(
                            currentFpsCap.toFloat(),
                            android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                        )
                    }
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "wallpaper operation failed: ${e.javaClass.simpleName}")
                }
            }
        }

        private fun applyFpsCapToWebView() {
            webView?.evaluateJavascript(buildFpsCapScript(currentFpsCap), null)
        }

        override fun onTouchEvent(event: MotionEvent?) {
            super.onTouchEvent(event)
            if (event == null || webView == null) return
            
            val scaledEvent = MotionEvent.obtain(event)
            if (currentScale != 1.0f) {
                // C-4: transform every pointer, not just the first (setLocation
                // only moves pointer 0, so multi-touch coordinates drifted).
                val matrix = android.graphics.Matrix()
                matrix.setScale(currentScale, currentScale)
                scaledEvent.transform(matrix)
            }
            // 轉發觸控事件給 WebView，讓 HTML 能接收互動
            webView?.dispatchTouchEvent(scaledEvent)
            scaledEvent.recycle()
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            updateRenderingState()
        }

        /**
         * The VirtualDisplay renders into this surface. Once the surface is gone it must not keep
         * pointing at it: when a new surface arrives with the same size, updateWebViewScale() would
         * otherwise see "size unchanged" and never rebuild the display, leaving the wallpaper frozen.
         * Zeroing the remembered size forces a rebuild on the next onSurfaceChanged.
         */
        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            releaseVirtualDisplay()
            lastRenderWidth = 0
            lastRenderHeight = 0
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            super.onDestroy()
            watchdog.stop()
            // Separate try blocks: if the first unregister throws, the second receiver must still go.
            try {
                this@LoomviewLiveWallpaper.unregisterReceiver(screenStateReceiver)
            } catch (e: Exception) {
                // Ignore if not registered
            }
            try {
                this@LoomviewLiveWallpaper.unregisterReceiver(batteryReceiver)
            } catch (e: Exception) {
                // Ignore if not registered
            }
            engineScope.cancel()
            releaseVirtualDisplay()
            webView?.apply {
                // destroy() must not be called while the WebView is still attached to a window.
                (parent as? ViewGroup)?.removeView(this)
                stopLoading()
                onPause()
                destroy()
            }
            webView = null
        }

        private fun recreateVirtualDisplay(holder: SurfaceHolder, width: Int, height: Int) {
            releaseVirtualDisplay()
            if (width <= 0 || height <= 0 || !holder.surface.isValid) return

            // A failure here (e.g. a vendor restriction) must leave the wallpaper blank, not crash the service.
            virtualDisplay = try {
                displayManager?.createVirtualDisplay(
                    "LoomviewWallpaper",
                    width,
                    height,
                    resources.displayMetrics.densityDpi,
                    holder.surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                )
            } catch (e: Exception) {
                Log.e(TAG, "createVirtualDisplay failed: ${e.javaClass.simpleName}")
                null
            }

            virtualDisplay?.display?.let { display ->
                // 使用 Presentation 將 WebView 附著在一個真實的、硬體加速的 Window 上，
                // 這樣 WebGL 才能成功建立 Pipeline。這是 Live Wallpaper 中嵌入 WebView 的最佳實踐。
                presentation = object : Presentation(this@LoomviewLiveWallpaper, display) {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
                        
                        webView?.let {
                            (it.parent as? ViewGroup)?.removeView(it)
                            val container = android.widget.FrameLayout(context)
                            val lp = it.layoutParams ?: android.widget.FrameLayout.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            container.addView(it, lp)
                            setContentView(container)
                        }
                    }
                }
                
                try {
                    presentation?.show()
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "wallpaper operation failed: ${e.javaClass.simpleName}")
                    Unit
                }
            }
        }

        private fun releaseVirtualDisplay() {
            try {
                presentation?.dismiss()
            } catch (e: Exception) {
                // Ignore
            }
            presentation = null
            
            virtualDisplay?.release()
            virtualDisplay = null
        }
    }
}
