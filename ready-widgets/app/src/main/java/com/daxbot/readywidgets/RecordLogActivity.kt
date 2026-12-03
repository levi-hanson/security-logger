package com.daxbot.readywidgets

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Record a captain's log entry: opens listening, shows the words as they come, and saves on
 * Stop. Opened from the quick-settings tile (also over the lock screen), the widget's Log
 * button, or the app icon's long-press menu. Android's recognizer stops after a pause, so
 * it is restarted until Stop is pressed, and each stretch is added to the entry.
 */
class RecordLogActivity : Activity() {
    private lateinit var text: EditText
    private lateinit var status: TextView
    private lateinit var stop: Button

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var committed = ""
    private var partial = ""
    private var listening = false
    private var stopping = false
    private var saved = false
    /** True once the current listening stretch has reported its end; later callbacks from it are ignored. */
    private var stretchDone = true
    private var startedAt = 0L
    private var lastWordsAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setTitle("Captain's log")
        setContentView(R.layout.activity_record_log)

        text = findViewById(R.id.entry)
        status = findViewById(R.id.status)
        stop = findViewById(R.id.stop)
        findViewById<TextView>(R.id.when_label).text =
            LocalDateTime.now().format(DateTimeFormatter.ofPattern("EEE MMM d, h:mm a"))
        findViewById<Button>(R.id.cancel).setOnClickListener { cancel() }
        stop.setOnClickListener { onStopPressed() }

        when {
            !SpeechRecognizer.isRecognitionAvailable(this) -> typeInstead("Voice typing isn't available on this phone. Type the entry, or use your keyboard's mic.")
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> startListening()
            else -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQUEST_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
        else typeInstead("Microphone access is off. Type the entry, or allow the microphone in the app's settings.")
    }

    private fun startListening() {
        if (!stretchDone) return
        val now = System.currentTimeMillis()
        if (startedAt == 0L) {
            startedAt = now
            lastWordsAt = now
        }
        // Stop on its own if left running (in a pocket, or forgotten), so it can't keep adding to the entry.
        if (now - lastWordsAt > IDLE_LIMIT_MILLIS) {
            autoStop("No speech for a while, so the entry was saved.")
            return
        }
        if (now - startedAt > MAX_RECORDING_MILLIS) {
            autoStop("Recording reached 15 minutes, so the entry was saved.")
            return
        }
        stretchDone = false
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        listening = true
        text.isFocusable = false
        stop.text = "Stop & save"
        status.text = "Listening…"
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                // Hints only; many phones still end a stretch after a couple of seconds of quiet.
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L),
        )
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!stopping) status.text = "Listening… tap Stop & save when you're done."
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (stretchDone) return
            val heard = best(partialResults)
            if (heard.isNotEmpty() && heard != partial) lastWordsAt = System.currentTimeMillis()
            partial = heard
            show()
        }

        override fun onResults(results: Bundle?) {
            // Some phones report a stretch's end twice; adding it twice repeated the text.
            if (stretchDone) return
            stretchDone = true
            appendHeard(best(results).ifEmpty { partial })
            partial = ""
            show()
            if (stopping) save() else if (listening) restartSoon()
        }

        override fun onError(error: Int) {
            if (stretchDone) return
            stretchDone = true
            appendHeard(partial)
            partial = ""
            show()
            if (stopping) {
                save()
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (listening) restartSoon()
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> if (listening) restartSoon(600)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    typeInstead("Microphone access is off. Type the entry, or allow the microphone in the app's settings.")
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                    typeInstead("Voice typing needs a connection right now. Type the rest, or use your keyboard's mic, then Save.")
                else -> typeInstead("Listening stopped (error $error). Finish by typing, then Save.")
            }
        }
    }

    /** Adds a finished stretch of speech to the entry, without the words it repeats (see [merge]). */
    private fun appendHeard(raw: String) {
        if (raw.isBlank()) return
        lastWordsAt = System.currentTimeMillis()
        committed = merge(committed, raw)
    }

    private fun autoStop(message: String) {
        listening = false
        stopping = true
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        save()
    }

    private fun restartSoon(delay: Long = 150) {
        handler.postDelayed({ if (listening && !stopping && !isFinishing) startListening() }, delay)
    }

    private fun onStopPressed() {
        if (!listening) {
            committed = text.text.toString()
            save()
            return
        }
        stopping = true
        listening = false
        stop.isEnabled = false
        status.text = "Saving…"
        recognizer?.stopListening()
        // If the recognizer never reports back, save what was heard.
        handler.postDelayed({ save() }, 2500)
    }

    /** Leaves listening and lets the person finish by typing. Keeps what was heard. */
    private fun typeInstead(message: String) {
        listening = false
        recognizer?.cancel()
        status.text = message
        stop.text = "Save"
        stop.isEnabled = true
        text.isFocusableInTouchMode = true
        text.isFocusable = true
        text.setText(committed)
        text.setSelection(text.text.length)
        text.requestFocus()
    }

    private fun save() {
        if (saved) return
        saved = true
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
        val entry = merge(committed, partial).trim()
        if (entry.isEmpty()) {
            Toast.makeText(this, "Nothing heard, so nothing was logged.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        CaptainsLog.add(this, entry, if (text.isFocusable) "typed" else "voice")
        val note = if (CaptainsLog.endpoint(this) == null) {
            "Saved on the phone. Add your sheet's address in Ready Widgets to send it."
        } else {
            "Logged."
        }
        Toast.makeText(this, note, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun cancel() {
        saved = true
        listening = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
        finish()
    }

    /** Leaving mid-entry (screen off, another app, Back) keeps what was said. */
    override fun onStop() {
        super.onStop()
        if (!saved && !isChangingConfigurations) {
            listening = false
            stopping = true
            if (text.isFocusable) committed = text.text.toString()
            save()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }

    private fun show() {
        if (text.isFocusable) return
        text.setText(merge(committed, partial))
        text.setSelection(text.text.length)
    }

    private fun best(bundle: Bundle?): String =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

    /**
     * Joins a new stretch onto the entry. Some phones hand back each stretch with the stretches
     * before it repeated at its start ("express interest", then "express interest in being a
     * lead"), so when the new stretch opens by restating the end of the entry, that end is
     * replaced by the new stretch (which also takes any word the recognizer corrected) instead
     * of being added again. Matching allows about one differing word in twelve.
     */
    private fun merge(entry: String, stretch: String): String {
        val heard = stretch.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        if (heard.isEmpty()) return entry.trim()
        val words = entry.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        if (words.isEmpty()) return heard.joinToString(" ")
        fun same(a: String, b: String) = a.trim('.', ',', '?', '!').equals(b.trim('.', ',', '?', '!'), ignoreCase = true)
        var restated = 0
        for (j in maxOf(0, words.size - 400) until words.size) {
            val n = words.size - j
            // A one-word tail ("express", then "express interest in…") counts only before a longer stretch.
            if ((n < 2 && heard.size < 3) || !same(words[j], heard[0])) continue
            // The stretch may restate the tail and go on, or be cut short partway through it.
            val compared = minOf(n, heard.size)
            var mismatches = 0
            for (k in 0 until compared) if (!same(words[j + k], heard[k])) mismatches++
            // A stretch shorter than the tail only counts as a repeat if it's long enough not to be a common phrase.
            if (mismatches <= compared / 12 && (compared == n || (compared == heard.size && heard.size >= 4))) {
                restated = n
                break
            }
        }
        return if (restated > 0 && heard.size >= restated) {
            (words.dropLast(restated) + heard).joinToString(" ")
        } else if (restated > 0) {
            // A shorter repeat of the tail adds nothing.
            words.joinToString(" ")
        } else {
            (words + heard).joinToString(" ")
        }
    }

    companion object {
        private const val REQUEST_MIC = 1
        private val WHITESPACE = Regex("\\s+")
        private const val IDLE_LIMIT_MILLIS = 90_000L
        private const val MAX_RECORDING_MILLIS = 15 * 60_000L
    }
}
