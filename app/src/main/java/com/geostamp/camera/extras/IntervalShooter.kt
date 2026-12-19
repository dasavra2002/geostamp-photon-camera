package com.geostamp.camera.extras

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import android.os.SystemClock
import kotlin.math.ceil

/** Progress of a running interval run: [taken] of [total] photos taken so far. */
data class IntervalProgress(val taken: Int, val total: Int)

/**
 * Repeat / interval shooting: takes N photos, one every X seconds, through the camera's normal
 * shutter path, so every photo gets its own exposure, processing, GPS fix and stamp.
 *
 * A shutter press while a run is going stops it. Between shots the camera's countdown shows the
 * seconds to the next photo.
 */
class IntervalShooter(
    private val scope: CoroutineScope,
    private val settings: ExtrasSettings,
    /** True while the camera is still taking or saving the previous photo. */
    private val isBusy: () -> Boolean,
    /** False when the camera left photo mode; the run then ends. */
    private val canShoot: () -> Boolean,
    /** Fires the shutter once, skipping the self-timer. */
    private val shoot: () -> Unit,
    /** Shows seconds on the camera's countdown; 0 hides it. */
    private val setCountdown: (Int) -> Unit,
) {
    private val _progress = MutableStateFlow<IntervalProgress?>(null)
    val progress: StateFlow<IntervalProgress?> = _progress.asStateFlow()

    private var job: Job? = null

    /** True while the shooter itself is pressing the shutter. */
    @Volatile
    var isFiring = false
        private set

    val isRunning: Boolean get() = job?.isActive == true

    /**
     * Called for every photo shutter press. Returns true when the press was used here (a run
     * started or stopped) and the caller must not take a photo itself.
     */
    fun onShutter(selfTimerSeconds: Int): Boolean {
        if (isFiring) return false
        if (isRunning) {
            stop()
            return true
        }
        if (!settings.intervalEnabled) return false
        start(settings.intervalCount.value, settings.intervalSeconds.value, selfTimerSeconds)
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        _progress.value = null
        setCountdown(0)
    }

    private fun start(total: Int, intervalSeconds: Int, selfTimerSeconds: Int) {
        job?.cancel()
        _progress.value = IntervalProgress(0, total)
        job = scope.launch {
            try {
                for (i in selfTimerSeconds downTo 1) {
                    setCountdown(i)
                    delay(1000)
                }
                setCountdown(0)
                for (shot in 1..total) {
                    val startedAt = SystemClock.elapsedRealtime()
                    waitUntilIdle()
                    if (!canShoot()) break
                    isFiring = true
                    try {
                        shoot()
                    } finally {
                        isFiring = false
                    }
                    _progress.value = IntervalProgress(shot, total)
                    if (shot == total) break
                    val nextAt = startedAt + intervalSeconds * 1000L
                    while (true) {
                        val left = nextAt - SystemClock.elapsedRealtime()
                        if (left <= 0) break
                        setCountdown(ceil(left / 1000.0).toInt())
                        delay(minOf(left, 250L))
                    }
                    setCountdown(0)
                }
            } finally {
                isFiring = false
                setCountdown(0)
                _progress.value = null
            }
        }
    }

    /** Waits (up to a minute) for the previous photo to finish before the next shot. */
    private suspend fun waitUntilIdle() {
        val giveUpAt = SystemClock.elapsedRealtime() + 60_000L
        while (isBusy() && SystemClock.elapsedRealtime() < giveUpAt) delay(50)
    }
}
