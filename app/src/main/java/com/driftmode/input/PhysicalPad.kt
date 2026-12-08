package com.driftmode.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Captures physical Bluetooth/USB gamepad events.
 * Supports intercepting a configurable snap keyCode so it triggers Drift Mode center snap
 * without being forwarded to the Xbox.
 */
class PhysicalPad(
    var snapKeyCodeProvider: () -> Int = { KeyEvent.KEYCODE_BUTTON_THUMBL },
    var onSnapTriggered: () -> Unit = {}
) {
    @Volatile var buttonMask: Int = 0
        private set
    @Volatile var lx: Float = 0f
        private set
    @Volatile var ly: Float = 0f
        private set
    @Volatile var rx: Float = 0f
        private set
    @Volatile var ry: Float = 0f
        private set
    @Volatile var lt: Float = 0f
        private set
    @Volatile var rt: Float = 0f
        private set
    @Volatile var lastEventMonoNs: Long = 0L
        private set
    @Volatile var controllerConnected: Boolean = false
        private set
    @Volatile var controllerName: String = "No controller"
        private set

    fun isGamepadDevice(device: InputDevice?): Boolean {
        if (device == null) return false
        val src = device.sources
        return (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isGamepadDevice(event.device)) return false
        controllerConnected = true
        event.device?.name?.let { if (it.isNotBlank()) controllerName = it }

        val snapKey = snapKeyCodeProvider()
        if (event.keyCode == snapKey) {
            lastEventMonoNs = System.nanoTime()
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                onSnapTriggered()
            }
            // Intercepted: never forwarded to Xbox
            return true
        }

        val bit = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> GamepadButtons.BTN_A
            KeyEvent.KEYCODE_BUTTON_B -> GamepadButtons.BTN_B
            KeyEvent.KEYCODE_BUTTON_X -> GamepadButtons.BTN_X
            KeyEvent.KEYCODE_BUTTON_Y -> GamepadButtons.BTN_Y
            KeyEvent.KEYCODE_BUTTON_L1 -> GamepadButtons.BTN_LB
            KeyEvent.KEYCODE_BUTTON_R1 -> GamepadButtons.BTN_RB
            KeyEvent.KEYCODE_BUTTON_THUMBL -> GamepadButtons.BTN_L3
            KeyEvent.KEYCODE_BUTTON_THUMBR -> GamepadButtons.BTN_R3
            KeyEvent.KEYCODE_BUTTON_START -> GamepadButtons.BTN_MENU
            KeyEvent.KEYCODE_BUTTON_SELECT -> GamepadButtons.BTN_VIEW
            KeyEvent.KEYCODE_BUTTON_MODE -> GamepadButtons.BTN_XBOX
            KeyEvent.KEYCODE_DPAD_UP -> GamepadButtons.BTN_DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> GamepadButtons.BTN_DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> GamepadButtons.BTN_DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> GamepadButtons.BTN_DPAD_RIGHT
            else -> return false
        }
        lastEventMonoNs = System.nanoTime()
        if (event.action == KeyEvent.ACTION_DOWN) {
            buttonMask = buttonMask or bit
        } else if (event.action == KeyEvent.ACTION_UP) {
            buttonMask = buttonMask and bit.inv()
        }
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_JOYSTICK) == 0 &&
            (event.source and InputDevice.SOURCE_GAMEPAD) == 0
        ) return false

        controllerConnected = true
        event.device?.name?.let { if (it.isNotBlank()) controllerName = it }
        lastEventMonoNs = System.nanoTime()

        lx = deadzone(event.getAxisValue(MotionEvent.AXIS_X))
        ly = deadzone(-event.getAxisValue(MotionEvent.AXIS_Y))
        rx = deadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        ry = deadzone(-event.getAxisValue(MotionEvent.AXIS_RZ))

        lt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        ).coerceIn(0f, 1f)
        rt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        ).coerceIn(0f, 1f)

        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var hatMask = buttonMask and (
            GamepadButtons.BTN_DPAD_UP or GamepadButtons.BTN_DPAD_DOWN or
                GamepadButtons.BTN_DPAD_LEFT or GamepadButtons.BTN_DPAD_RIGHT
            ).inv()
        if (hx < -0.5f) hatMask = hatMask or GamepadButtons.BTN_DPAD_LEFT
        if (hx > 0.5f) hatMask = hatMask or GamepadButtons.BTN_DPAD_RIGHT
        if (hy < -0.5f) hatMask = hatMask or GamepadButtons.BTN_DPAD_UP
        if (hy > 0.5f) hatMask = hatMask or GamepadButtons.BTN_DPAD_DOWN
        buttonMask = hatMask
        return true
    }

    private fun deadzone(v: Float): Float = if (abs(v) < 0.02f) 0f else v.coerceIn(-1f, 1f)
}
