package com.geostamp.camera.extras

import android.view.KeyEvent

/**
 * Keys sent by Bluetooth shutter remotes, selfie sticks and wired headset buttons. Remotes that
 * send volume-up are already covered by Photon's volume key setting.
 */
object RemoteShutterKeys {
    private val keys = setOf(
        KeyEvent.KEYCODE_CAMERA,
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
    )

    fun isShutterKey(keyCode: Int): Boolean = keyCode in keys
}
