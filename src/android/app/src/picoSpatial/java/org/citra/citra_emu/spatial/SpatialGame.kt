package org.citra.citra_emu.spatial

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.video.DisplayMode
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.R
import org.citra.citra_emu.ui.main.MainActivity
import org.citra.citra_emu.utils.GpuDriverHelper

internal const val TAG = "CitraSpatial"

/** Keep both producers alive until the native renderer has drained both Vulkan swapchains. */
internal class GamePanel(val entity: Entity, val texture: SurfaceRenderTexture) {
    val surface = texture.acquireSurface()

    fun close() {
        entity.destroy()
        texture.close()
    }
}

/** One emulation thread shared by two independently positioned PICO windows. */
internal class SpatialGame(
    private val topActivity: SpatialGameActivity,
    private val path: String,
    private val titleId: Long,
) {
    companion object {
        var current by mutableStateOf<SpatialGame?>(null)
    }

    private external fun resolveResolutionFactor(titleId: Long): Int
    private external fun setSpatialResolution(factor: Int)

    // Snapshot the scale for this game: resizing a panel changes its mesh, not its pixels.
    val resolutionFactor = resolveResolutionFactor(titleId)
    val stereoWidth = 2 * 400 * resolutionFactor
    val touchWidth = 320 * resolutionFactor
    val screenHeight = 240 * resolutionFactor

    private val main = Handler(Looper.getMainLooper())
    var touchActivity: SpatialTouchActivity? = null
    private var upper: GamePanel? = null
    private var lower: GamePanel? = null
    private var started = false
    private var touching = false
    var stopping by mutableStateOf(false)
        private set
    var paused by mutableStateOf(false)
        private set
    var stereo by mutableStateOf(true)
        private set

    private val panelTimeout = Runnable {
        if (current === this && !started) panelFailed()
    }

    init {
        main.postDelayed(panelTimeout, 15000)
    }

    fun panelFailed() {
        if (stopping) return
        Toast.makeText(topActivity, R.string.spatial_panel_error, Toast.LENGTH_LONG).show()
        stop()
    }

    fun attach(panel: GamePanel, top: Boolean) {
        if (stopping || started || panel.surface?.isValid != true) {
            panel.close()
            panelFailed()
            return
        }
        if (top) {
            upper = panel
            applyStereo(true)
        } else {
            lower = panel
        }
        val primary = upper?.surface ?: return
        val secondary = lower?.surface ?: return
        main.removeCallbacks(panelTimeout)
        // RunCitra only constructs the secondary window if both surfaces already exist.
        setSpatialResolution(resolutionFactor)
        NativeLibrary.surfaceChanged(primary, true)
        NativeLibrary.secondarySurfaceChanged(secondary)
        started = true
        if (titleId != 0L) NativeLibrary.playTimeManagerStart(titleId)
        Log.i(TAG, "Starting title ${titleId.toString(16)} at ${resolutionFactor}x: " +
            "SBS ${stereoWidth}x$screenHeight, touch ${touchWidth}x$screenHeight")
        Thread({
            try {
                NativeLibrary.initializeGpuDriver(
                    topActivity.applicationInfo.nativeLibraryDir + "/",
                    GpuDriverHelper.driverInstallationPath,
                    GpuDriverHelper.customDriverData.libraryName,
                    "${topActivity.filesDir}/gpu/vk_file_redirect/",
                )
                NativeLibrary.run(path)
            } finally {
                NativeLibrary.secondarySurfaceDestroyed()
                NativeLibrary.surfaceDestroyed()
                setSpatialResolution(0)
                main.post {
                    if (titleId != 0L && !paused) NativeLibrary.playTimeManagerStop()
                    finish()
                }
            }
        }, "SpatialEmulation").start()
    }

    fun applyStereo(enabled: Boolean) {
        val video = upper?.entity?.components?.get(VideoComponent::class.java) ?: return
        video.setDisplayMode(if (enabled) DisplayMode.STEREO else DisplayMode.MONO)
        stereo = video.getDisplayMode() == DisplayMode.STEREO
        Log.i(TAG, "Upper screen: ${video.getDisplayMode()}")
    }

    fun togglePause() {
        if (stopping || !NativeLibrary.isRunning()) return
        if (paused) {
            NativeLibrary.unPauseEmulation()
            if (titleId != 0L) NativeLibrary.playTimeManagerStart(titleId)
        } else {
            releaseTouch()
            NativeLibrary.pauseEmulation()
            if (titleId != 0L) NativeLibrary.playTimeManagerStop()
        }
        paused = !paused
    }

    fun touch(x: Float, y: Float, down: Boolean) {
        if (paused || stopping || !NativeLibrary.isRunning()) return
        val px = (x * touchWidth).coerceIn(0f, touchWidth - 1f)
        val py = (y * screenHeight).coerceIn(0f, screenHeight - 1f)
        if (down) {
            touching = NativeLibrary.onSecondaryTouchEvent(px, py, true)
        } else if (touching) {
            NativeLibrary.onSecondaryTouchMoved(px, py)
        }
    }

    fun releaseTouch() {
        if (touching && NativeLibrary.isRunning()) NativeLibrary.onSecondaryTouchEvent(0f, 0f, false)
        touching = false
    }

    fun stop() {
        if (stopping) return
        stopping = true
        releaseTouch()
        if (!started) {
            finish()
            return
        }
        // Closing a panel during system.Load must not call stopEmulation on a null window.
        fun stopWhenReady() {
            if (current !== this) return
            if (NativeLibrary.isRunning()) NativeLibrary.stopEmulation()
            else main.postDelayed(::stopWhenReady, 50)
        }
        stopWhenReady()
    }

    private fun finish() {
        stopping = true
        main.removeCallbacks(panelTimeout)
        current = null
        val host = touchActivity?.takeUnless { it.isDestroyed } ?: topActivity
        if (!host.isDestroyed) host.startActivity(Intent(host, MainActivity::class.java))
        touchActivity?.finish()
        topActivity.finish()
        lower?.close()
        upper?.close()
        lower = null
        upper = null
        Log.i(TAG, "Spatial game stopped")
    }
}
