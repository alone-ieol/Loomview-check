package com.loomview.app.util

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.ValueCallback
import android.webkit.WebView

/**
 * Pure bookkeeping for the heartbeat (no Android types, so it can be unit tested on the JVM).
 *
 * Every tick the owner asks [onTick] what to do:
 *  - [Step.SEND_PING]: nothing is outstanding -> send a ping and remember when.
 *  - [Step.IDLE]: a ping is outstanding but not overdue yet (or the watchdog is inactive).
 *  - [Step.HUNG]: the outstanding ping has not been answered for [timeoutMs] -> the page is stuck.
 *
 * Going inactive (page paused / screen off) forgets the outstanding ping, so a long pause can never be
 * mistaken for a hang, and a late answer to a forgotten ping is ignored via [generation].
 */
internal class HeartbeatTracker(private val timeoutMs: Long) {

    enum class Step { IDLE, SEND_PING, HUNG }

    private var sentAtMs = NO_PING

    /** Identifies the "epoch" a ping belongs to; bumped whenever outstanding state is discarded. */
    var generation = 0
        private set

    fun onTick(nowMs: Long, active: Boolean): Step {
        if (!active) {
            reset()
            return Step.IDLE
        }
        if (sentAtMs != NO_PING) {
            if (nowMs - sentAtMs >= timeoutMs) {
                reset()
                return Step.HUNG
            }
            return Step.IDLE
        }
        sentAtMs = nowMs
        return Step.SEND_PING
    }

    /** The renderer answered the ping that was sent in epoch [pingGeneration]. */
    fun onAck(pingGeneration: Int) {
        if (pingGeneration == generation) sentAtMs = NO_PING
    }

    fun reset() {
        sentAtMs = NO_PING
        generation++
    }

    private companion object {
        const val NO_PING = Long.MIN_VALUE
    }
}

/**
 * Detects a WebView whose page is stuck (e.g. `while (true) {}`) and tells the owner to deal with it.
 *
 * Why this exists: `WebViewClient.onRenderProcessGone` only fires when the renderer *dies*. A page that
 * simply never returns keeps the renderer alive and burning CPU/battery, and the viewer never closes.
 *
 * How: every [intervalMs] a trivial `evaluateJavascript("1")` is sent. It is answered by the renderer's
 * main thread, so it does not come back while a script is looping. If a ping stays unanswered for
 * [timeoutMs], [onHung] is called. This needs no input events (a wallpaper gets almost none) and works
 * on every supported API level.
 *
 * Pings are only sent while [isActive] returns true. When the page is paused (wallpaper hidden, screen
 * off, activity in the background) nothing is sent and nothing can time out. Everything runs on the main
 * thread; call [start] / [stop] from the main thread too.
 *
 * Limits: this catches a blocked main thread. It does not catch a page that stays responsive while
 * using a lot of memory or GPU time.
 */
class WebViewWatchdog(
    private val webViewProvider: () -> WebView?,
    private val isActive: () -> Boolean,
    private val onHung: () -> Unit,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val tracker = HeartbeatTracker(timeoutMs)
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            if (running) handler.postDelayed(this, intervalMs)
        }
    }

    fun start() {
        if (running) return
        running = true
        tracker.reset()
        handler.postDelayed(tick, intervalMs)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
        tracker.reset()
    }

    /**
     * Forget any ping that is in flight. Call this when the WebView is replaced: the old one is gone
     * and will never answer, which would otherwise be mistaken for a hang of the new one.
     */
    fun reset() {
        tracker.reset()
    }

    private fun step() {
        val webView = webViewProvider()
        if (webView == null) {
            tracker.reset()
            return
        }
        // uptimeMillis (not elapsedRealtime): time spent in deep sleep must not count as a stall.
        when (tracker.onTick(SystemClock.uptimeMillis(), isActive())) {
            HeartbeatTracker.Step.SEND_PING -> sendPing(webView)
            HeartbeatTracker.Step.HUNG -> onHung()
            HeartbeatTracker.Step.IDLE -> Unit
        }
    }

    private fun sendPing(webView: WebView) {
        val pingGeneration = tracker.generation
        try {
            webView.evaluateJavascript("1", ValueCallback { tracker.onAck(pingGeneration) })
        } catch (_: Exception) {
            tracker.reset()
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 5_000L
        const val DEFAULT_TIMEOUT_MS = 15_000L
    }
}
