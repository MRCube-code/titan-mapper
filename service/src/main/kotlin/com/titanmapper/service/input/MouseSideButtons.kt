package com.titanmapper.service.input

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.titanmapper.core.model.MouseButton

/**
 * Decides whether a KEYCODE_BACK / KEYCODE_FORWARD key event is really a mouse's side button
 * (M4 / M5) rather than the phone's own Back.
 *
 * The old rule only accepted events whose originating device itself reports a mouse source. Many
 * mice (a gaming mouse behind a 2.4G dongle, the one in the field report) expose their side
 * buttons through a *second, keyboard-type* input node of the same product, so that rule failed:
 * Back was treated as an ordinary key and navigated, and Forward (which has no key mapping)
 * was dropped entirely, so it could never be registered or remapped.
 *
 * A Back/Forward key is a mouse button when:
 *  - it is KEYCODE_FORWARD (a phone has no Forward key), or
 *  - the originating device is a mouse, or
 *  - another connected node with the SAME vendor+product is a mouse (the dongle case).
 * Events injected by this app (virtual keyboard device) are never treated as mouse buttons, so a
 * binding that outputs Back/Forward can't re-trigger itself.
 */
object MouseSideButtons {

    fun buttonFor(event: KeyEvent): MouseButton? {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_BACK && code != KeyEvent.KEYCODE_FORWARD) return null
        if (event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) return null
        val button = if (code == KeyEvent.KEYCODE_BACK) MouseButton.BACK else MouseButton.FORWARD
        val device = InputDevice.getDevice(event.deviceId)
        if (code == KeyEvent.KEYCODE_FORWARD) return button
        if (device == null) return null
        if (isMouse(device)) return button
        if (device.vendorId != 0 && hasMouseSibling(device)) return button
        return null
    }

    private fun isMouse(device: InputDevice): Boolean =
        device.supportsSource(InputDevice.SOURCE_MOUSE) || device.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE)

    private fun hasMouseSibling(device: InputDevice): Boolean =
        InputDevice.getDeviceIds().any { id ->
            id != device.id && InputDevice.getDevice(id)?.let {
                it.vendorId == device.vendorId && it.productId == device.productId && isMouse(it)
            } == true
        }
}
