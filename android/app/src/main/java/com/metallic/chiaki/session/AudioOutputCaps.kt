// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import android.content.Context
import android.util.Log
import com.metallic.chiaki.common.Preferences

/**
 * The stream audio to ask the console for, read at each stream start: [audio3d] = the Audio setting is 3D Audio.
 * [surroundChannels] stays 0: a PS5 pads the game's stereo into every surround layout (only front L/R carry sound,
 * measured locally and on PS5 cloud), and asking for surround at higher bitrates has crashed Remote Play on a PS5.
 */
object AudioOutputCaps {
    const val surroundChannels = 0
    @Volatile var audio3d = false
        private set

    fun refresh(context: Context) {
        audio3d = Preferences(context).streamAudioMode == Preferences.STREAM_AUDIO_3D
        Log.i("AudioOutputCaps", "stream audio: ${if (audio3d) "3D Audio" else "stereo"}")
    }
}
