package org.citra.citra_emu.spatial

import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.pico.spatial.ui.platform.stub.SpatialStubActivity
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.utils.ButtonSwapUtils
import org.citra.citra_emu.vr.utils.VRUtils

class SpatialGameActivity : GameWindowActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra("SelectedGame")
        if (path.isNullOrBlank() || SpatialGame.current != null) {
            finish()
            return
        }
        game = SpatialGame(this, path, intent.getLongExtra("SelectedTitleId", 0L))
        SpatialGame.current = game
    }
}

class SpatialTouchActivity : GameWindowActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        game = SpatialGame.current
        val session = game
        if (session == null || session.stopping) finish() else session.touchActivity = this
    }
}

// Either spatial window can receive the Android input focus.
abstract class GameWindowActivity : SpatialStubActivity() {
    private val pad = SpatialGamepad()
    internal var game: SpatialGame? = null

    override fun onDestroy() {
        game?.stop()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent) = pad.key(event) || super.dispatchKeyEvent(event)
    override fun dispatchGenericMotionEvent(event: MotionEvent) =
        pad.motion(event) || super.dispatchGenericMotionEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            pad.release()
            game?.releaseTouch()
        }
    }
}

private class SpatialGamepad {
    private val pressed = mutableSetOf<Int>()

    private fun button(code: Int, down: Boolean) {
        if (!NativeLibrary.isRunning()) {
            pressed.clear()
            return
        }
        val changed = if (down) pressed.add(code) else pressed.remove(code)
        if (!changed) return
        val state = if (down) NativeLibrary.ButtonState.PRESSED else NativeLibrary.ButtonState.RELEASED
        NativeLibrary.onGamePadEvent("Spatial gamepad", code, state)
    }

    fun key(event: KeyEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_GAMEPAD) &&
            !event.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
            !(event.isFromSource(InputDevice.SOURCE_DPAD) &&
                event.device?.supportsSource(InputDevice.SOURCE_GAMEPAD) == true)
        ) return false

        // Unhandled gamepad B/A can be re-dispatched as Back/DPAD_CENTER by Android.
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            return true
        }
        val mapped = VRUtils.ButtonType.androidToNativeLibrary(event.keyCode)
            ?: return false
        if (event.repeatCount == 0 &&
            (event.action == KeyEvent.ACTION_UP || event.action == KeyEvent.ACTION_DOWN)
        ) {
            button(ButtonSwapUtils.applyBYSwap(mapped), event.action == KeyEvent.ACTION_DOWN)
        }
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            release()
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE && NativeLibrary.isRunning()) {
            fun axis(id: Int) = event.getAxisValue(id).let { if (kotlin.math.abs(it) < 0.12f) 0f else it }
            val keys = NativeLibrary.ButtonType
            NativeLibrary.onGamePadMoveEvent("Spatial gamepad", keys.STICK_LEFT,
                axis(MotionEvent.AXIS_X), axis(MotionEvent.AXIS_Y))
            NativeLibrary.onGamePadMoveEvent("Spatial gamepad", keys.STICK_C,
                axis(MotionEvent.AXIS_Z), axis(MotionEvent.AXIS_RZ))
            val x = axis(MotionEvent.AXIS_HAT_X)
            val y = axis(MotionEvent.AXIS_HAT_Y)
            button(keys.DPAD_LEFT, x < -0.5f)
            button(keys.DPAD_RIGHT, x > 0.5f)
            button(keys.DPAD_UP, y < -0.5f)
            button(keys.DPAD_DOWN, y > 0.5f)
        }
        return true
    }

    fun release() {
        pressed.toList().forEach { button(it, false) }
        if (NativeLibrary.isRunning()) {
            NativeLibrary.onGamePadMoveEvent("Spatial gamepad", NativeLibrary.ButtonType.STICK_LEFT, 0f, 0f)
            NativeLibrary.onGamePadMoveEvent("Spatial gamepad", NativeLibrary.ButtonType.STICK_C, 0f, 0f)
        }
    }

}
