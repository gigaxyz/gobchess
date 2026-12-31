package com.gob.chess.vision

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.gob.chess.util.AppLog
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class ScreenCapture(
    private val service: AccessibilityService,
    private val executor: Executor,
    private val hideOverlays: (Boolean) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val requestSeq = AtomicInteger(0)
    private var pending: Runnable? = null

    fun cancel() {
        requestSeq.incrementAndGet()
        pending?.let { main.removeCallbacks(it) }
        pending = null
    }

    fun capture(onFailure: ((Int) -> Unit)? = null, done: (Frame?) -> Unit) {
        val reqId = requestSeq.incrementAndGet()
        pending?.let { main.removeCallbacks(it) }
        pending = null

        if (Build.VERSION.SDK_INT >= 34) {
            val apps = service.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val win = apps.firstOrNull { it.isActive } ?: apps.firstOrNull { it.isFocused } ?: apps.firstOrNull()
            if (win != null) {
                val bounds = Rect().also { win.getBoundsInScreen(it) }
                try {
                    service.takeScreenshotOfWindow(win.id, executor, callback(reqId, bounds, false, onFailure, done))
                    return
                } catch (e: Exception) {
                    AppLog.w("Pencere görüntüsü alınamadı: ${e.message}")
                }
            }
        }
        hideOverlays(true)
        val task = Runnable {
            pending = null
            if (reqId != requestSeq.get()) { hideOverlays(false); return@Runnable }
            try {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback(reqId, null, true, onFailure, done))
            } catch (e: Exception) {
                AppLog.e("Ekran görüntüsü", e)
                hideOverlays(false)
                safeDeliver(reqId, done, null)
            }
        }
        pending = task
        main.postDelayed(task, 50)
    }

    private fun safeDeliver(reqId: Int, done: (Frame?) -> Unit, frame: Frame?) {
        try {
            executor.execute { if (reqId == requestSeq.get()) done(frame) }
        } catch (_: RejectedExecutionException) {}
    }

    private fun callback(
        reqId: Int, bounds: Rect?, restore: Boolean,
        onFailure: ((Int) -> Unit)?, done: (Frame?) -> Unit
    ) = object : AccessibilityService.TakeScreenshotCallback {
        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
            if (restore) main.post { hideOverlays(false) }
            if (reqId != requestSeq.get()) {
                try { result.hardwareBuffer.close() } catch (_: Exception) {}
                return
            }
            done(convert(result, bounds))
        }

        override fun onFailure(errorCode: Int) {
            if (restore) main.post { hideOverlays(false) }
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
