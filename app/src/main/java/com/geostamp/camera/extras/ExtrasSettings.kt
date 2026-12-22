package com.geostamp.camera.extras

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import com.hinnka.mycamera.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Cinema and photo crop guides drawn on the viewfinder. [ratio] is width / height in landscape. */
enum class FrameGuide(val ratio: Float, @StringRes val labelRes: Int) {
    OFF(0f, R.string.extras_frame_guide_off),
    R_239(2.39f, R.string.extras_frame_guide_239),
    R_2(2f, R.string.extras_frame_guide_2),
    R_185(1.85f, R.string.extras_frame_guide_185),
    R_16_9(16f / 9f, R.string.extras_frame_guide_16_9),
    R_3_2(1.5f, R.string.extras_frame_guide_3_2),
    R_1(1f, R.string.extras_frame_guide_1),
    R_4_5(0.8f, R.string.extras_frame_guide_4_5),
    R_9_16(9f / 16f, R.string.extras_frame_guide_9_16);
}

/** Which way a focus bracket run steps the lens from the focused subject. */
enum class FocusBracketRange(@StringRes val labelRes: Int) {
    AROUND_SUBJECT(R.string.extras_focus_bracket_around),
    TO_INFINITY(R.string.extras_focus_bracket_to_infinity),
}

/** Where the ghost overlay image comes from. */
enum class GhostSource(@StringRes val labelRes: Int) {
    LAST_PHOTO(R.string.extras_ghost_source_last),
    PICKED_IMAGE(R.string.extras_ghost_source_picked),
}

/**
 * GeoStamp's camera extras (the features modelled on Open Camera's behaviour): viewfinder aids,
 * interval shooting, auto-level and hands-free shutter triggers. Kept apart from Photon's own
 * preferences so upstream Photon updates merge cleanly.
 */
class ExtrasSettings private constructor(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("geostamp_extras", Context.MODE_PRIVATE)

    // Viewfinder aids
    val zebraEnabled = BoolSetting("zebra_enabled", false)
    /** Luma level (percent of full scale) at and above which zebra stripes are drawn. */
    val zebraThresholdPercent = IntSetting("zebra_threshold", 95, ZEBRA_THRESHOLD_RANGE)
    val frameGuide = EnumSetting("frame_guide", FrameGuide.OFF, FrameGuide.entries)
    val ghostEnabled = BoolSetting("ghost_enabled", false)
    val ghostSource = EnumSetting("ghost_source", GhostSource.LAST_PHOTO, GhostSource.entries)
    val ghostImageUri = StringSetting("ghost_image_uri")
    /** Opacity of the ghost image, in percent. */
    val ghostOpacityPercent = IntSetting("ghost_opacity", 40, GHOST_OPACITY_RANGE)

    // Capture
    /** Photos per interval run; 0 or 1 turns interval shooting off. */
    val intervalCount = IntSetting("interval_count", 0, INTERVAL_COUNT_RANGE)
    val intervalSeconds = IntSetting("interval_seconds", 5, INTERVAL_SECONDS_RANGE)
    val autoLevel = BoolSetting("auto_level", false)
    /** Photos per focus bracket run; 0 or 1 turns focus bracketing off. */
    val focusBracketFrames = IntSetting("focus_bracket_frames", 0, FOCUS_BRACKET_RANGE)
    val focusBracketRange = EnumSetting("focus_bracket_range", FocusBracketRange.AROUND_SUBJECT, FocusBracketRange.entries)

    // Hands-free shutter
    val clapShutter = BoolSetting("clap_shutter", false)
    /** Loudness, in percent of the clap detector's range, needed to fire the shutter. */
    val clapSensitivityPercent = IntSetting("clap_sensitivity", 60, CLAP_SENSITIVITY_RANGE)
    val voiceShutter = BoolSetting("voice_shutter", false)
    val remoteButtons = BoolSetting("remote_buttons", true)

    // Video
    /** Write the GPS position into each video file (the standard MP4 location tag). */
    val videoLocation = BoolSetting("video_location", true)
    /** Time-lapse: one video frame every this many milliseconds; 0 records normal video. */
    val timeLapseIntervalMs = IntSetting("time_lapse_interval_ms", 0, TIME_LAPSE_RANGE_MS)
    /** Slow motion capture rate (120 or 240 fps); 0 records normal video. */
    val slowMotionFps = IntSetting("slow_motion_fps", 0, 0..240)
    /** Video: let the camera lower the frame rate in the dark (e.g. 30 to 15-24 fps) for longer exposures. */
    val lowLightFrameRate = BoolSetting("low_light_frame_rate", false)
    /** Video: show and set the manual shutter as a shutter angle instead of a speed. */
    val shutterAngle = BoolSetting("shutter_angle", false)
    /** Video: SDR, or HLG / HDR10 straight from the camera where the phone supports it. */
    val videoDynamicRange = EnumSetting("video_dynamic_range", VideoDynamicRange.SDR, VideoDynamicRange.entries)

    val intervalEnabled: Boolean get() = intervalCount.value > 1

    inner class BoolSetting(private val key: String, default: Boolean) {
        private val state = MutableStateFlow(prefs.getBoolean(key, default))
        val flow: StateFlow<Boolean> = state.asStateFlow()
        var value: Boolean
            get() = state.value
            set(v) {
                state.value = v
                prefs.edit().putBoolean(key, v).apply()
            }
    }

    inner class IntSetting(private val key: String, default: Int, val range: IntRange) {
        private val state = MutableStateFlow(prefs.getInt(key, default).coerceIn(range))
        val flow: StateFlow<Int> = state.asStateFlow()
        var value: Int
            get() = state.value
            set(v) {
                val clamped = v.coerceIn(range)
                state.value = clamped
                prefs.edit().putInt(key, clamped).apply()
            }
    }

    inner class StringSetting(private val key: String) {
        private val state = MutableStateFlow(prefs.getString(key, null))
        val flow: StateFlow<String?> = state.asStateFlow()
        var value: String?
            get() = state.value
            set(v) {
                state.value = v
                prefs.edit().putString(key, v).apply()
            }
    }

    inner class EnumSetting<E : Enum<E>>(private val key: String, default: E, entries: List<E>) {
        private val state = MutableStateFlow(
            prefs.getString(key, null)?.let { name -> entries.firstOrNull { it.name == name } } ?: default
        )
        val flow: StateFlow<E> = state.asStateFlow()
        var value: E
            get() = state.value
            set(v) {
                state.value = v
                prefs.edit().putString(key, v.name).apply()
            }
    }

    companion object {
        val ZEBRA_THRESHOLD_RANGE = 70..100
        val GHOST_OPACITY_RANGE = 10..90
        val INTERVAL_COUNT_RANGE = 0..999
        val INTERVAL_SECONDS_RANGE = 1..3600
        val CLAP_SENSITIVITY_RANGE = 10..100
        val TIME_LAPSE_RANGE_MS = 0..600_000
        val FOCUS_BRACKET_RANGE = 0..50

        @Volatile
        private var instance: ExtrasSettings? = null

        fun get(context: Context): ExtrasSettings =
            instance ?: synchronized(this) {
                instance ?: ExtrasSettings(context).also { instance = it }
            }
    }
}
