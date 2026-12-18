package com.geostamp.camera.extras

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The lens focus the camera had before a bracket run, restored afterwards. */
data class FocusState(val isAutoFocus: Boolean, val distanceDiopters: Float)

/**
 * Focus bracketing: one shutter press takes a series of photos while stepping the lens focus,
 * for focus stacking in an editor. Each photo goes through the camera's normal shutter path, so
 * it gets its own processing, GPS fix and stamp.
 *
 * Focus is stepped evenly in dioptres (1 / metres), which spaces the sharp zones about evenly
 * in depth. The run starts from the focus the camera has at the press (autofocus result or the
 * manual setting) and goes either to infinity or around that point, see [FocusBracketRange].
 */
class FocusBracketShooter(
    private val scope: CoroutineScope,
    private val settings: ExtrasSettings,
    private val isBusy: () -> Boolean,
    private val canShoot: () -> Boolean,
    /** Current focus, and the closest the lens can focus in dioptres (0 = fixed focus). */
    private val currentFocus: () -> FocusState,
    private val minimumFocusDiopters: () -> Float,
    private val setManualFocus: (Float) -> Unit,
    private val restoreFocus: (FocusState) -> Unit,
    private val shoot: () -> Unit,
) {
    private val _progress = MutableStateFlow<IntervalProgress?>(null)
    val progress: StateFlow<IntervalProgress?> = _progress.asStateFlow()

    private var job: Job? = null

    @Volatile
    var isFiring = false
        private set

    val isRunning: Boolean get() = job?.isActive == true

    /** Returns true when the press started or stopped a bracket run. */
    fun onShutter(): Boolean {
        if (isFiring) return false
        if (isRunning) {
            stop()
            return true
        }
        val frames = settings.focusBracketFrames.value
        if (frames < 2) return false
        val minFocus = minimumFocusDiopters()
        if (minFocus <= 0f) return false // Fixed-focus lens: nothing to bracket.
        start(frames, minFocus, settings.focusBracketRange.value)
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun start(frames: Int, minFocus: Float, range: FocusBracketRange) {
        val before = currentFocus()
        val steps = focusSteps(before.distanceDiopters.coerceIn(0f, minFocus), minFocus, frames, range)
        _progress.value = IntervalProgress(0, steps.size)
        job = scope.launch {
            try {
                steps.forEachIndexed { index, diopters ->
                    waitUntilIdle()
                    if (!canShoot()) return@launch
                    setManualFocus(diopters)
                    // Give the lens time to move; the next preview frames show the new focus.
                    delay(LENS_SETTLE_MS)
                    isFiring = true
                    try {
                        shoot()
                    } finally {
                        isFiring = false
                    }
                    _progress.value = IntervalProgress(index + 1, steps.size)
                }
                waitUntilIdle()
            } finally {
                isFiring = false
                _progress.value = null
                withContext(NonCancellable) { restoreFocus(before) }
            }
        }
    }

    private suspend fun waitUntilIdle() {
        val giveUpAt = SystemClock.elapsedRealtime() + 60_000L
        while (isBusy() && SystemClock.elapsedRealtime() < giveUpAt) delay(50)
    }

    companion object {
        private const val LENS_SETTLE_MS = 350L

        /**
         * Focus distances (dioptres) for a run of [frames] photos starting at [start].
         * [FocusBracketRange.TO_INFINITY] goes from the subject to infinity (0 dioptres);
         * [FocusBracketRange.AROUND_SUBJECT] covers half the subject distance in front of and
         * behind it (in dioptres, x1.5 to x0.5), clamped to the lens's range.
         */
        fun focusSteps(start: Float, minFocus: Float, frames: Int, range: FocusBracketRange): List<Float> {
            val (near, far) = when (range) {
                FocusBracketRange.TO_INFINITY -> start to 0f
                FocusBracketRange.AROUND_SUBJECT -> {
                    // At infinity there is nothing behind; cover the first metre instead.
                    val centre = if (start <= 0.01f) minOf(1f, minFocus) / 2f else start
                    (centre * 1.5f).coerceAtMost(minFocus) to (centre * 0.5f)
                }
            }
            if (frames < 2 || near <= far) return listOf(near)
            return List(frames) { i -> near + (far - near) * i / (frames - 1) }
        }
    }
}
