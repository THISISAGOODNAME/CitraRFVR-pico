package org.citra.citra_emu.spatial

import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.preference.PreferenceManager
import com.pico.spatial.ui.platform.stub.SpatialStubActivity
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.NativeLibrary.ButtonType
import org.citra.citra_emu.features.hotkeys.Hotkey
import org.citra.citra_emu.features.settings.model.view.InputBindingSetting
import org.citra.citra_emu.utils.ButtonSwapUtils
import org.citra.citra_emu.utils.ControllerMappingHelper
import kotlin.math.abs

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
    private val pad = SpatialGamepad { game?.stop() }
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

private class SpatialGamepad(private val closeGame: () -> Unit) {
    private val prefs = PreferenceManager.getDefaultSharedPreferences(CitraApplication.appContext)
    private val heldKeys = mutableMapOf<Pair<Int, Int>, Set<Int>>()
    private val heldAxes = mutableSetOf<Int>()
    private val pressed = mutableSetOf<Int>()
    private var axisDevice: InputDevice? = null
    private var mappings = emptyList<InputBindingSetting.DefaultAxisMapping>()
    private val circle = FloatArray(2)
    private val cStick = FloatArray(2)
    private val dpad = FloatArray(2)

    // A physical button and an axis can hold the same guest button at the same time.
    private fun syncButtons() {
        if (!NativeLibrary.isRunning()) return
        pressed.removeAll { code ->
            val released = code !in heldAxes && heldKeys.values.none { code in it }
            if (released) {
                NativeLibrary.onGamePadEvent("Spatial gamepad", code, NativeLibrary.ButtonState.RELEASED)
            }
            released
        }
        fun press(code: Int) {
            if (pressed.add(code)) {
                NativeLibrary.onGamePadEvent("Spatial gamepad", code, NativeLibrary.ButtonState.PRESSED)
            }
        }
        heldKeys.values.forEach { buttons -> buttons.forEach { press(it) } }
        heldAxes.forEach { press(it) }
    }

    fun key(event: KeyEvent): Boolean {
        val gamepad = event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            event.device?.supportsSource(InputDevice.SOURCE_GAMEPAD) == true
        val explicit = prefs.contains(InputBindingSetting.getInputButtonKey(event))
        if (!gamepad && !explicit) return false
        val key = event.deviceId to InputBindingSetting.translateEventToKeyId(event)
        if (event.action == KeyEvent.ACTION_UP && heldKeys.remove(key) != null) {
            syncButtons()
            return true
        }
        // Some Android pads report both an analog trigger and a synthetic L2/R2 key.
        if (!explicit && hasMappedTrigger(event.keyCode)) return true
        val buttons = InputBindingSetting.resolveButtons(prefs, key.second)
        if (buttons.isEmpty()) {
            // Never let unbound gamepad A/B fall through to Android as Center/Back.
            return gamepad && (KeyEvent.isGamepadButton(event.keyCode) ||
                event.keyCode == KeyEvent.KEYCODE_BACK ||
                event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER)
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 ||
            key in heldKeys || !NativeLibrary.isRunning()
        ) return true
        if (Hotkey.CLOSE_GAME.button in buttons) {
            closeGame()
            return true
        }
        heldKeys[key] = buttons.filterNot { code -> Hotkey.entries.any { it.button == code } }
            .mapTo(mutableSetOf(), ButtonSwapUtils::applyBYSwap)
        syncButtons()
        return true
    }

    private fun hasMappedTrigger(key: Int): Boolean {
        fun mapped(axis: Int) = prefs.contains(InputBindingSetting.getInputAxisButtonKey(axis))
        return when (key) {
            KeyEvent.KEYCODE_BUTTON_L2 -> mapped(MotionEvent.AXIS_LTRIGGER) || mapped(MotionEvent.AXIS_BRAKE)
            KeyEvent.KEYCODE_BUTTON_R2 -> mapped(MotionEvent.AXIS_RTRIGGER) || mapped(MotionEvent.AXIS_GAS)
            else -> false
        }
    }

    fun motion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            release()
            return true
        }
        if (event.actionMasked != MotionEvent.ACTION_MOVE || !NativeLibrary.isRunning()) return true
        val device = event.device ?: return true
        if (axisDevice !== device) {
            axisDevice = device
            mappings = device.motionRanges.filter { it.source and InputDevice.SOURCE_CLASS_JOYSTICK != 0 }
                .mapNotNull { InputBindingSetting.resolveAxis(prefs, it.axis) }
        }
        circle.fill(0f)
        cStick.fill(0f)
        dpad.fill(0f)
        heldAxes.clear()
        for (mapping in mappings) {
            val axis = mapping.hostAxis
            val raw = ControllerMappingHelper.scaleAxis(device, axis, event.getAxisValue(axis))
            if (abs(raw) < 0.12f) continue
            val value = if (mapping.inverted) -raw else raw
            when (val code = mapping.guestButton) {
                ButtonType.STICK_LEFT -> circle[mapping.orientation] = value
                ButtonType.STICK_C -> cStick[mapping.orientation] = value
                ButtonType.DPAD -> dpad[mapping.orientation] = value
                ButtonType.TRIGGER_L, ButtonType.TRIGGER_R, ButtonType.BUTTON_ZL, ButtonType.BUTTON_ZR ->
                    heldAxes.add(code)
            }
        }
        if (dpad[0] < -0.5f) heldAxes.add(ButtonType.DPAD_LEFT)
        if (dpad[0] > 0.5f) heldAxes.add(ButtonType.DPAD_RIGHT)
        if (dpad[1] < -0.5f) heldAxes.add(ButtonType.DPAD_UP)
        if (dpad[1] > 0.5f) heldAxes.add(ButtonType.DPAD_DOWN)
        syncButtons()
        NativeLibrary.onGamePadMoveEvent("Spatial gamepad", ButtonType.STICK_LEFT, circle[0], circle[1])
        NativeLibrary.onGamePadMoveEvent("Spatial gamepad", ButtonType.STICK_C, cStick[0], cStick[1])
        return true
    }

    fun release() {
        heldKeys.clear()
        heldAxes.clear()
        syncButtons()
        pressed.clear()
        if (NativeLibrary.isRunning()) {
            NativeLibrary.onGamePadMoveEvent("Spatial gamepad", ButtonType.STICK_LEFT, 0f, 0f)
            NativeLibrary.onGamePadMoveEvent("Spatial gamepad", ButtonType.STICK_C, 0f, 0f)
        }
    }
}
