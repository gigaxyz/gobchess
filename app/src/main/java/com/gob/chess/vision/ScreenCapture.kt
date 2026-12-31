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
import kotlin.math.abs

class ScreenCapture(
    private val service: AccessibilityService,
    private val executor: Executor,
    private val hideOverlays: (Boolean) -> Boolean
) {
    private val main = Handler(Looper.getMainLooper())
    private val requestSeq = AtomicInteger(0)
    private var frameCb: Choreographer.FrameCallback? = null
    private var pendingTask: Runnable? = null

    private var roiBuf = IntArray(0)
    private var fullBuf = IntArray(0)

    fun cancel() {
        requestSeq.incrementAndGet()
        frameCb?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCb = null
        pendingTask?.let { main.removeCallbacks(it) }
        pendingTask = null
    }

    fun capture(
        roi: BoardRect? = null,
        keepCopy: Boolean = false,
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
                        win.id, executor,
                        callback(reqId, bounds, roi, keepCopy, false, keepOverlaysHidden, onFailure, done)
                    )
                    return
                } catch (e: Exception) {
                    AppLog.w("Pencere görüntüsü alınamadı: ${e.message}")
                }
            }
        }

        val hidAny = hideOverlays(true)
        if (!hidAny) {
            takeDisplayShot(reqId, roi, keepCopy, keepOverlaysHidden, onFailure, done)
            return
        }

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
                if (ticks >= 2 && waited >= 32L) {
                    frameCb = null
                    takeDisplayShot(reqId, roi, keepCopy, keepOverlaysHidden, onFailure, done)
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
                        takeDisplayShot(reqId, roi, keepCopy, keepOverlaysHidden, onFailure, done)
                    }
                    pendingTask = task
                    main.postDelayed(task, (32L - waited).coerceAtLeast(1L))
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
        roi: BoardRect?,
        keepCopy: Boolean,
        keepOverlaysHidden: Boolean,
        onFailure: ((Int) -> Unit)?,
        done: (Frame?) -> Unit
    ) {
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY, executor,
                callback(reqId, null, roi, keepCopy, true, keepOverlaysHidden, onFailure, done)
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
        reqId: Int,
        bounds: Rect?,
        roi: BoardRect?,
        keepCopy: Boolean,
        restore: Boolean,
        keepOverlaysHidden: Boolean,
        onFailure: ((Int) -> Unit)?,
        done: (Frame?) -> Unit
    ) = object : AccessibilityService.TakeScreenshotCallback {
        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
            if (restore && !keepOverlaysHidden) main.postAtFrontOfQueue { hideOverlays(false) }
            if (reqId != requestSeq.get()) {
                try { result.hardwareBuffer.close() } catch (_: Exception) {}
                return
            }
            done(convert(result, bounds, roi, keepCopy))
        }

        override fun onFailure(errorCode: Int) {
            if (restore && !keepOverlaysHidden) main.postAtFrontOfQueue { hideOverlays(false) }
            if (reqId != requestSeq.get()) return
            if (errorCode != 3) AppLog.w("Ekran görüntüsü hatası: $errorCode")
            onFailure?.invoke(errorCode)
            done(null)
        }
    }

    private fun acquireBuffer(size: Int, isRoi: Boolean, keepCopy: Boolean): IntArray {
        if (keepCopy) return IntArray(size)
        val cur = if (isRoi) roiBuf else fullBuf
        if (cur.size >= size) return cur
        val fresh = IntArray(size)
        if (isRoi) roiBuf = fresh else fullBuf = fresh
        return fresh
    }

    private fun convert(
        result: AccessibilityService.ScreenshotResult,
        bounds: Rect?,
        roi: BoardRect?,
        keepCopy: Boolean
    ): Frame? {
        return try {
            val hb = result.hardwareBuffer
            val sw = try {
                val wrapped = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                wrapped?.recycle()
                copy
            } finally {
                hb.close()
            } ?: return null

            try {
                val originLeft = bounds?.left ?: 0
                val originTop = bounds?.top ?: 0
                val logicalW = bounds?.width()?.takeIf { it > 0 } ?: sw.width
                val logicalH = bounds?.height()?.takeIf { it > 0 } ?: sw.height
                val sx = sw.width.toFloat() / logicalW
                val sy = sw.height.toFloat() / logicalH

                // Hızlı yol: kilitli tahta karesi (+16px pay) varsa sadece o bölgeyi çıkar
                if (roi != null && abs(sx - sy) < 0.05f) {
                    val margin = 16
                    val mx = (roi.x - margin).coerceAtLeast(originLeft)
                    val my = (roi.y - margin).coerceAtLeast(originTop)
                    val mr = (roi.x + roi.size + margin).coerceAtMost(originLeft + logicalW)
                    val mb = (roi.y + roi.size + margin).coerceAtMost(originTop + logicalH)
                    val mw = mr - mx
                    val mh = mb - my
                    val bx = ((mx - originLeft) * sx).toInt()
                    val by = ((my - originTop) * sy).toInt()
                    val bw = (mw * sx).toInt()
                    val bh = (mh * sy).toInt()
                    if (mw >= roi.size && mh >= roi.size &&
                        bx >= 0 && by >= 0 && bw >= 64 && bh >= 64 &&
                        bx + bw <= sw.width && by + bh <= sw.height
                    ) {
                        if (abs(sx - 1f) < 0.01f && abs(sy - 1f) < 0.01f) {
                            val buf = acquireBuffer(bw * bh, isRoi = true, keepCopy = keepCopy)
                            sw.getPixels(buf, 0, bw, bx, by, bw, bh)
                            return Frame(buf, bw, bh, originLeft + bx, originTop + by)
                        } else {
                            val crop = Bitmap.createBitmap(sw, bx, by, bw, bh)
                            val scaled = Bitmap.createScaledBitmap(crop, mw, mh, true)
                            if (crop !== sw && crop !== scaled) crop.recycle()
                            val buf = acquireBuffer(mw * mh, isRoi = true, keepCopy = keepCopy)
                            scaled.getPixels(buf, 0, mw, 0, 0, mw, mh)
                            if (scaled !== sw) scaled.recycle()
                            return Frame(buf, mw, mh, mx, my)
                        }
                    }
                }

                // Tam ekran yolu (ilk arama veya kalibrasyon)
                var image = sw
                var ownsScaled = false
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0 &&
                    (sw.width != bounds.width() || sw.height != bounds.height())
                ) {
                    image = Bitmap.createScaledBitmap(sw, bounds.width(), bounds.height(), true)
                    ownsScaled = (image !== sw)
                }
                try {
                    val px = acquireBuffer(image.width * image.height, isRoi = false, keepCopy = keepCopy)
                    image.getPixels(px, 0, image.width, 0, 0, image.width, image.height)
                    Frame(px, image.width, image.height, originLeft, originTop)
                } finally {
                    if (ownsScaled) image.recycle()
                }
            } finally {
                sw.recycle()
            }
        } catch (e: Exception) {
            AppLog.e("Görüntü dönüştürme", e)
            null
        }
    }
}
