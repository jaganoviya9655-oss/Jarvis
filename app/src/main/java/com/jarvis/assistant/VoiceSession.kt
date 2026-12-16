package com.jarvis.assistant

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** One wake-up: listen, think, act, speak (and listen again if Jarvis asked a question). Main thread only. */
class VoiceSession(
    private val ctx: Context,
    private val speaker: Speaker,
    private val overlay: Overlay,
    private val brain: Brain
) {
    private val audio = ctx.getSystemService(AudioManager::class.java)

    suspend fun run() {
        brain.newConversation()
        overlay.show("Listening…")
        beep()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            ).build()
        try {
            var turns = 0
            var heard = listen(focus)
            while (heard != null && turns++ < 4) {
                overlay.show("“$heard”\nThinking…")
                val reply = brain.handle(heard)
                if (reply.isBlank()) break
                overlay.show(reply)
                speaker.speak(reply)
                if (!reply.trimEnd().endsWith("?")) break
                overlay.show("Listening…")
                beep()
                heard = listen(focus)
            }
            if (heard == null) {
                overlay.show("I didn't catch that.")
                delay(1200)
            }
        } finally {
            audio.abandonAudioFocus(null)
            overlay.hide()
        }
    }

    private suspend fun listen(focus: AudioFocusRequest): String? {
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            overlay.show("Speech recognition isn't available on this phone.")
            return null
        }
        audio.requestAudioFocus(focus)
        val text = withTimeoutOrNull(20_000) { recognize() }
        audio.abandonAudioFocusRequest(focus)
        return text?.takeIf { it.isNotBlank() }
    }

    private suspend fun recognize(): String? = suspendCancellableCoroutine { cont ->
        val recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
        fun finish(result: String?) {
            if (cont.isActive) cont.resume(result)
            Handler(Looper.getMainLooper()).post { recognizer.destroy() }
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) = finish(null)
            override fun onResults(results: Bundle?) =
                finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { overlay.show("“$it”") }
            }
        })
        cont.invokeOnCancellation { recognizer.destroy() }
        recognizer.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
        )
    }

    private suspend fun beep() {
        val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
        delay(150)
        tone.release()
    }
}
