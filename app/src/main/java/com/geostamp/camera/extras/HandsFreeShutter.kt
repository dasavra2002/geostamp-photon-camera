package com.geostamp.camera.extras

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hinnka.mycamera.R
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

private const val TAG = "HandsFreeShutter"

/**
 * Runs the clap and voice shutters while the camera screen is resumed and [active] is true
 * (photo mode, not recording). Each trigger calls [onShutter] on the main thread.
 */
@Composable
fun HandsFreeShutterEffect(active: Boolean, onShutter: () -> Unit) {
    val context = LocalContext.current
    val settings = ExtrasSettings.get(context)
    val clapOn by settings.clapShutter.flow.collectAsState()
    val voiceOn by settings.voiceShutter.flow.collectAsState()
    val sensitivity by settings.clapSensitivityPercent.flow.collectAsState()
    val currentOnShutter by rememberUpdatedState(onShutter)
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val running = active && resumed && hasMicPermission(context)
    DisposableEffect(running, clapOn, sensitivity) {
        val detector = if (running && clapOn) {
            ClapDetector(sensitivity) { currentOnShutter() }.also { it.start() }
        } else null
        onDispose { detector?.stop() }
    }
    DisposableEffect(running, voiceOn) {
        val listener = if (running && voiceOn) {
            VoiceShutter(context) { currentOnShutter() }.also { it.start() }
        } else null
        onDispose { listener?.stop() }
    }
}

fun hasMicPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/**
 * Listens to the microphone for a short, loud sound well above the room's background level
 * (a clap or a snap) and calls [onClap] on the main thread.
 */
class ClapDetector(sensitivityPercent: Int, private val onClap: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    /** Peak level (0..1 of full scale) a clap must reach; higher sensitivity lowers it. */
    private val peakThreshold = 0.95f - 0.85f * (sensitivityPercent.coerceIn(0, 100) / 100f)
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // Checked by the caller.
    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "ClapDetector").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val sampleRate = 16_000
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return
        val frame = ShortArray(sampleRate / 50) // 20 ms
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuffer, frame.size * 4)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Clap detector could not open the microphone", e)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }
        try {
            record.startRecording()
            var background = 0.02f
            var lastClapAt = 0L
            while (running) {
                val read = record.read(frame, 0, frame.size)
                if (read <= 0) continue
                var peak = 0
                var sum = 0.0
                for (i in 0 until read) {
                    val v = abs(frame[i].toInt())
                    if (v > peak) peak = v
                    sum += v
                }
                val peakLevel = peak / 32768f
                val meanLevel = (sum / read / 32768.0).toFloat()
                val now = SystemClock.elapsedRealtime()
                // A clap is a sharp peak far above the recent average level.
                if (peakLevel >= peakThreshold && peakLevel > background * 6f && now - lastClapAt > 1500) {
                    lastClapAt = now
                    main.post { if (running) onClap() }
                }
                background += 0.05f * (meanLevel - background)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Clap detector stopped", e)
        } finally {
            runCatching { record.stop() }
            record.release()
        }
    }
}

/**
 * Listens for a shutter word ("cheese", "capture", and the translations in the app's strings)
 * with Android's speech recogniser, restarting after each phrase, and calls [onWord].
 */
class VoiceShutter(context: Context, private val onWord: () -> Unit) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private val words: List<String> = appContext.getString(R.string.extras_voice_shutter_words)
        .split(',')
        .map { normalize(it) }
        .filter { it.isNotEmpty() }

    fun start() {
        if (running) return
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            Log.w(TAG, "No speech recogniser on this device; voice shutter is unavailable")
            return
        }
        running = true
        recognizer = createRecognizer().apply { setRecognitionListener(listener) }
        listen()
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        recognizer?.run {
            runCatching { cancel() }
            destroy()
        }
        recognizer = null
    }

    private fun createRecognizer(): SpeechRecognizer =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
        ) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
        } else {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        }

    private fun listen() {
        if (!running) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        runCatching { recognizer?.startListening(intent) }
            .onFailure { Log.w(TAG, "Voice shutter could not start listening", it) }
    }

    private fun restartSoon(delayMs: Long) {
        if (!running) return
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ listen() }, delayMs)
    }

    private fun matches(results: Bundle?): Boolean {
        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        return heard.any { phrase ->
            val tokens = normalize(phrase).split(' ')
            words.any { word -> if (' ' in word) normalize(phrase).contains(word) else word in tokens }
        }
    }

    private var firedThisPhrase = false

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { firedThisPhrase = false }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!firedThisPhrase && matches(partialResults)) {
                firedThisPhrase = true
                onWord()
            }
        }

        override fun onResults(results: Bundle?) {
            if (!firedThisPhrase && matches(results)) onWord()
            restartSoon(250)
        }

        override fun onError(error: Int) {
            // "No match" and timeouts are normal between phrases; busy needs a longer pause.
            val wait = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { running = false; return }
                else -> 400L
            }
            restartSoon(wait)
        }
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
}
