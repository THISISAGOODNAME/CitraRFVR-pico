package org.citra.citra_emu.features.settings.model.view

import android.content.SharedPreferences
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.Proxy
import org.citra.citra_emu.NativeLibrary.ButtonType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputBindingSettingTest {
    // Match the typed preference reads, including Android's exception for legacy integers.
    private fun preferences(vararg entries: Pair<String, Any>): SharedPreferences {
        val values = mapOf(*entries)
        return Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            val key = args[0] as String
            when (method.name) {
                "contains" -> key in values
                "getInt", "getString", "getBoolean", "getStringSet" -> values[key] ?: args[1]
                else -> error("Unexpected preference call: $method")
            }
        } as SharedPreferences
    }

    @Test
    fun autoMapOverridesFaceButtonsButKeepsUnboundDefaults() {
        val prefs = preferences(
            "InputMapping_HostAxis_96" to ButtonType.BUTTON_B,
            "InputMapping_HostAxis_97" to ButtonType.BUTTON_A
        )
        assertEquals(setOf(ButtonType.BUTTON_B), InputBindingSetting.resolveButtons(prefs, KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(setOf(ButtonType.BUTTON_A), InputBindingSetting.resolveButtons(prefs, KeyEvent.KEYCODE_BUTTON_B))
        assertEquals(setOf(ButtonType.BUTTON_X), InputBindingSetting.resolveButtons(prefs, KeyEvent.KEYCODE_BUTTON_X))
    }

    @Test
    fun oldManualBindingDoesNotFireImplicitDefaultOrOldKey() {
        val prefs = preferences(
            "InputMapping_HostAxis_97" to setOf("700", "701"),
            "InputMapping_ReverseMapping_button_a" to "InputMapping_HostAxis_97"
        )
        assertEquals(setOf(ButtonType.BUTTON_A), InputBindingSetting.resolveButtons(prefs, KeyEvent.KEYCODE_BUTTON_B))
        assertTrue(InputBindingSetting.resolveButtons(prefs, KeyEvent.KEYCODE_BUTTON_A).isEmpty())
    }

    @Test
    fun intentionalMultiBindingIsPreserved() {
        val prefs = preferences(
            "InputMapping_HostAxis_97" to setOf("700", "701"),
            "InputMapping_ReverseMapping_button_a" to "InputMapping_HostAxis_97",
            "InputMapping_ReverseMapping_button_b" to "InputMapping_HostAxis_97"
        )
        assertEquals(
            setOf(ButtonType.BUTTON_A, ButtonType.BUTTON_B),
            InputBindingSetting.resolveButtons(prefs, KeyEvent.KEYCODE_BUTTON_B)
        )
    }

    @Test
    fun stickRemapHonorsOrientationAndInversionAndDisablesOldAxis() {
        val prefs = preferences(
            "InputMapping_HostAxis_14_GuestButton" to ButtonType.STICK_LEFT,
            "InputMapping_HostAxis_14_GuestOrientation" to 0,
            "InputMapping_HostAxis_14_Inverted" to true,
            "InputMapping_ReverseMapping_circlepad_axis_horizontal_0" to "InputMapping_HostAxis_14"
        )
        val mapping = checkNotNull(InputBindingSetting.resolveAxis(prefs, MotionEvent.AXIS_RZ))
        assertEquals(ButtonType.STICK_LEFT, mapping.guestButton)
        assertEquals(0, mapping.orientation)
        assertTrue(mapping.inverted)
        assertNull(InputBindingSetting.resolveAxis(prefs, MotionEvent.AXIS_X))
    }
}
