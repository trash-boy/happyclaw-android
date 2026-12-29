package io.happyclaw.android

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi

/** Demo must never send speech to a cloud recognizer, even if the system ignores EXTRA_PREFER_OFFLINE. */
internal interface CarOnDeviceSpeech {
    fun start(result: (String?) -> Unit)
    fun finish()
    fun cancel()
}

internal fun onDeviceSpeech(context: Context): CarOnDeviceSpeech? =
    if (Build.VERSION.SDK_INT >= 31 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)) {
        AndroidOnDeviceSpeech(context)
    } else null

@RequiresApi(31)
private class AndroidOnDeviceSpeech(private val context: Context) : CarOnDeviceSpeech {
    private var recognizer: SpeechRecognizer? = null

    override fun start(result: (String?) -> Unit) {
        val speech = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = speech
        speech.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                result(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onError(error: Int) = result(null)
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        speech.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
    }

    override fun finish() { recognizer?.stopListening() }

    override fun cancel() {
        val speech = recognizer ?: return
        recognizer = null
        try { speech.cancel() } finally { speech.destroy() }
    }
}
