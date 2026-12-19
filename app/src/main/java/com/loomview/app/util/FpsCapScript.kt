package com.loomview.app.util

/**
 * JavaScript that caps `requestAnimationFrame` to [buildFpsCapScript]'s `fps` (cooperative: a page can
 * still go around it, e.g. through a nested frame; the real limit is the surface frame rate).
 *
 * Design notes (the first version of this hook had two bugs):
 *  - Callbacks are queued and flushed together on an allowed frame, like the browser does. Previously a
 *    single shared "last time" meant that when two independent animation loops were running, only the
 *    first one ever ran and the others starved.
 *  - Every request gets its own id, and `cancelAnimationFrame` is wrapped to cancel that id. Previously
 *    cancelling had no effect while a request was being deferred, so a "stopped" animation kept running.
 *
 * The script is idempotent: injecting it again (page finished, FPS setting changed) only updates the cap.
 * Must not contain the dollar sign, because it is embedded in a Kotlin string template.
 */
internal fun buildFpsCapScript(fps: Int): String {
    val cap = fps.coerceIn(MIN_FPS, MAX_FPS)
    return """
        (function() {
            window.__loomview_fps = $cap;
            if (window.__loomview_raf_hooked) return;
            window.__loomview_raf_hooked = true;

            var nativeRaf = window.requestAnimationFrame.bind(window);
            var nextId = 1;
            var pending = {};
            var queue = [];
            var lastRun = -1000;
            var scheduled = false;

            function schedule() {
                if (scheduled) return;
                scheduled = true;
                nativeRaf(pump);
            }

            function pump(time) {
                scheduled = false;
                var interval = 1000 / window.__loomview_fps;
                if (time - lastRun >= interval - 1) {
                    lastRun = time;
                    var batch = queue;
                    queue = [];
                    for (var i = 0; i < batch.length; i++) {
                        var entry = batch[i];
                        if (!pending[entry.id]) continue;
                        delete pending[entry.id];
                        try {
                            entry.callback(time);
                        } catch (err) {
                            setTimeout(function() { throw err; }, 0);
                        }
                    }
                }
                if (queue.length > 0) schedule();
            }

            window.requestAnimationFrame = function(callback) {
                var id = nextId++;
                pending[id] = true;
                queue.push({ id: id, callback: callback });
                schedule();
                return id;
            };

            window.cancelAnimationFrame = function(id) {
                delete pending[id];
            };
        })();
    """.trimIndent()
}

private const val MIN_FPS = 1
private const val MAX_FPS = 120
