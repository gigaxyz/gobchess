package com.gob.chess.vision

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.gob.chess.util.AppLog
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class ScreenCapture(
    private val service: AccessibilityService,
    private val executor: Executor,
    private val hideOverlays: (Boolean) -> Boolean
) {
    private val main = Handler(Looper.getMainLooper())
    private val requestSeq = AtomicInteger(0)
    private var frameCb: Choreographer.FrameCallback? = null
    private var pendingTask: Runnable? = null

    fun cancel() {
        requestSeq.incrementAndGet()
        frameCb?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCb = null
        pendingTask?.let { main.removeCallbacks(it) }
        pendingTask = null
    }

    fun capture(
        keepOverlaysHidden: Boolean = false,
        onFailure: ((Int) -> Unit)? = null,
        done: (Frame?) -> Unit
    ) {
        val reqId = requestSeq.incrementAndGet()
        frameCb?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCb = null
        pendingTask?.let { main.removeCallbacks(it) }
        pendingTask = null

        if (Build.VERSION.SDK_INT >= 34) {
            val win = pickTargetWindow()
            if (win != null) {
                val bounds = Rect().also { win.getBoundsInScreen(it) }
                try {
                    service.takeScreenshotOfWindow(
                        win.id, executor, callback(reqId, bounds, false, keepOverlaysHidden, onFailure, done)
                    )
                    return
                } catch (e: Exception) {
                    AppLog.w("Pencere görüntüsü alınamadı: ${e.message}")
                }
            }
        }

        val hidAny = hideOverlays(true)
        if (!hidAny) {
            takeDisplayShot(reqId, keepOverlaysHidden, onFailure, done)
            return
        }

        // En az 2 VSync karesi + 34 ms bekle: oklar çekim anında ekrandan kesin temizlenmiş olur
        val startMs = SystemClock.uptimeMillis()
        var ticks = 0
        val choreo = Choreographer.getInstance()
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (reqId != requestSeq.get()) {
                    frameCb = null
                    if (!keepOverlaysHidden) hideOverlays(false)
                    return
                }
                ticks++
                val waited = SystemClock.uptimeMillis() - startMs
                if (ticks >= 2 && waited >= 34L) {
                    frameCb = null
                    takeDisplayShot(reqId, keepOverlaysHidden, onFailure, done)
                } else if (ticks < 2) {
                    choreo.postFrameCallback(this)
                } else {
                    frameCb = null
                    val task = Runnable {
                        pendingTask = null
                        if (reqId != requestSeq.get()) {
                            if (!keepOverlaysHidden) hideOverlays(false)
                            return@Runnable
                        }
                        takeDisplayShot(reqId, keepOverlaysHidden, onFailure, done)
                    }
                    pendingTask = task
                    main.postDelayed(task, (34L - waited).coerceAtLeast(1L))
                }
            }
        }
        frameCb = cb
        choreo.postFrameCallback(cb)
    }

    private fun pickTargetWindow(): AccessibilityWindowInfo? {
        val myPkg = service.packageName
        val tmp = Rect()
        val candidates = service.windows.filter { win ->
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@filter false
            val pkg = runCatching { win.root?.packageName?.toString() }.getOrNull()
            if (pkg == myPkg) return@filter false
            win.getBoundsInScreen(tmp)
            tmp.width() >= 240 && tmp.height() >= 240
        }
        if (candidates.isEmpty()) return null
        val largest = candidates.maxByOrNull { w ->
            w.getBoundsInScreen(tmp)
            tmp.width().toLong() * tmp.height().toLong()
        }
        val active = candidates.firstOrNull { it.isActive } ?: candidates.firstOrNull { it.isFocused }
        if (active != null && largest != null && active.id != largest.id) {
            active.getBoundsInScreen(tmp)
            val activeArea = tmp.width().toLong() * tmp.height().toLong()
            largest.getBoundsInScreen(tmp)
            val largestArea = tmp.width().toLong() * tmp.height().toLong()
            return if (activeArea * 3L >= largestArea) active else largest
        }
        return active ?: largest
    }

    private fun takeDisplayShot(
        reqId: Int,
        keepOverlaysHidden: Boolean,
        onFailure: ((Int) -> Unit)?,
        done: (Frame?) -> Unit
    ) {
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY, executor, callback(reqId, null, true, keepOverlaysHidden, onFailure, done)
            )
        } catch (e: Exception) {
            AppLog.e("Ekran görüntüsü", e)
            if (!keepOverlaysHidden) main.postAtFrontOfQueue { hideOverlays(false) }
            safeDeliver(reqId, done, null)
        }
    }

    private fun safeDeliver(reqId: Int, done: (Frame?) -> Unit, frame: Frame?) {
        try {
            executor.execute { if (reqId == requestSeq.get()) done(frame) }
        } catch (_: RejectedExecutionException) {}
    }

    private fun callback(
        reqId: Int, bounds: Rect?, restore: Boolean, keepOverlaysHidden: Boolean,
        onFailure: ((Int) -> Unit)?, done: (Frame?) -> Unit
    ) = object : AccessibilityService.TakeScreenshotCallback {
        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
            if (restore && !keepOverlaysHidden) main.postAtFrontOfQueue { hideOverlays(false) }
            if (reqId != requestSeq.get()) {
                try { result.hardwareBuffer.close() } catch (_: Exception) {}
                return
            }
            done(convert(result, bounds))
        }

        override fun onFailure(errorCode: Int) {
            if (restore && !keepOverlaysHidden) main.postAtFrontOfQueue { hideOverlays(false) }
            if (reqId != requestSeq.get()) return
            if (errorCode != 3) AppLog.w("Ekran görüntüsü hatası: $errorCode")
            onFailure?.invoke(errorCode)
            done(null)
        }
    }

    private fun convert(result: AccessibilityService.ScreenshotResult, bounds: Rect?): Frame? = try {
        val hb = result.hardwareBuffer
        val bmp = try {
            val wrapped = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
            val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
            wrapped?.recycle()
            copy
        } finally {
            hb.close()
        }
        bmp?.let { b ->
            var image = b
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0 &&
                (b.width != bounds.width() || b.height != bounds.height())
            ) {
                image = Bitmap.createScaledBitmap(b, bounds.width(), bounds.height(), true)
                b.recycle()
            }
            val px = IntArray(image.width * image.height)
            image.getPixels(px, 0, image.width, 0, 0, image.width, image.height)
            val frame = Frame(px, image.width, image.height, bounds?.left ?: 0, bounds?.top ?: 0)
            image.recycle()
            frame
        }
    } catch (e: Exception) {
        AppLog.e("Görüntü dönüştürme", e)
        null
    }
}
