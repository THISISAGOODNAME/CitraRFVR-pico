package org.citra.citra_emu.vr.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.Window
import android.view.WindowManager
import org.citra.citra_emu.utils.Log

/**
 * PICO can substitute the app mirror for the contents of a virtual display.
 * Keep the UI attached to a Presentation for layout, input and dialogs, but
 * draw the actual View hierarchy to the XR swapchain rather than copying the
 * virtual display's composited pixels.
 */
internal class PicoUiSurface(
    private val target: Surface,
    width: Int,
    height: Int,
    private val baseWindow: () -> Window?,
    private val inputWindow: () -> Window?
) {
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private val handler = Handler(Looper.getMainLooper())
    private var drawPending = false
    private var softwareCanvas = false
    private var posted = false
    private var reportedFailure = false
    private var closed = false
    private val drawFrame = Runnable {
        drawPending = false
        if (!closed) {
            try {
                drawWindows()
            } catch (e: RuntimeException) {
                if (!reportedFailure) {
                    Log.warning("PICO ribbon output: ${e.message}")
                    reportedFailure = true
                }
            }
        }
    }

    val displaySurface: Surface
        get() = reader.surface

    init {
        // Drain the backing display to keep its attached views and dialogs
        // runnable. A display update schedules one draw of those views.
        reader.setOnImageAvailableListener({ input ->
            if (closed) return@setOnImageAvailableListener
            input.acquireLatestImage()?.close()
            requestDraw()
        }, handler)
    }

    fun requestDraw() {
        if (closed || drawPending) return
        drawPending = true
        handler.postDelayed(drawFrame, 16)
    }

    private fun drawWindows() {
        val base = baseWindow() ?: return
        val view = base.decorView
        if (!target.isValid || view.width == 0 || view.height == 0) return
        val popup = inputWindow()?.takeIf { it !== base }
        val canvas = lockCanvas()
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            canvas.save()
            canvas.scale(canvas.width.toFloat() / view.width, canvas.height.toFloat() / view.height)
            view.draw(canvas)
            if (popup != null) {
                val popupView = popup.decorView
                val attrs = popup.attributes
                if (attrs.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) {
                    canvas.drawColor(Color.argb((255 * attrs.dimAmount).toInt(), 0, 0, 0))
                }
                val basePosition = IntArray(2)
                val popupPosition = IntArray(2)
                view.getLocationOnScreen(basePosition)
                popupView.getLocationOnScreen(popupPosition)
                canvas.translate(
                    (popupPosition[0] - basePosition[0]).toFloat(),
                    (popupPosition[1] - basePosition[1]).toFloat()
                )
                popupView.draw(canvas)
            }
            canvas.restore()
        } finally {
            target.unlockCanvasAndPost(canvas)
        }
        if (!posted) {
            Log.info("PICO ribbon: drew first UI frame (${view.width}x${view.height})")
            posted = true
        }
    }

    private fun lockCanvas(): Canvas {
        if (softwareCanvas) return target.lockCanvas(null)
        return try {
            target.lockHardwareCanvas()
        } catch (_: RuntimeException) {
            target.lockCanvas(null).also { softwareCanvas = true }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(drawFrame)
        reader.setOnImageAvailableListener(null, null)
        reader.close()
    }
}
