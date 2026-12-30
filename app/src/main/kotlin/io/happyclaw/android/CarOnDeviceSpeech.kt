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

internal interface OnDeviceSpeechRecognizer {
    fun setRecognitionListener(listener: RecognitionListener)
    fun startListening(intent: Intent)
    fun stopListening()
    fun cancel()
    fun destroy()
}

private class PlatformOnDeviceSpeechRecognizer(
    private val speech: SpeechRecognizer,
) : OnDeviceSpeechRecognizer {
    override fun setRecognitionListener(listener: RecognitionListener) = speech.setRecognitionListener(listener)
    override fun startListening(intent: Intent) = speech.startListening(intent)
    override fun stopListening() = speech.stopListening()
    override fun cancel() = speech.cancel()
    override fun destroy() = speech.destroy()
}

internal fun onDeviceSpeech(context: Context): CarOnDeviceSpeech? =
    if (Build.VERSION.SDK_INT >= 31) createOnDeviceSpeechApi31(context) else null

@RequiresApi(31)
private fun createOnDeviceSpeechApi31(context: Context): CarOnDeviceSpeech? =
    onDeviceSpeech(
        sdkInt = Build.VERSION.SDK_INT,
        isAvailable = { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) },
        createRecognizer = { PlatformOnDeviceSpeechRecognizer(SpeechRecognizer.createOnDeviceSpeechRecognizer(context)) },
    )

internal fun onDeviceSpeech(
    sdkInt: Int,
    isAvailable: () -> Boolean,
    createRecognizer: () -> OnDeviceSpeechRecognizer,
): CarOnDeviceSpeech? =
    if (sdkInt >= 31 && runCatching(isAvailable).getOrDefault(false)) {
        AndroidOnDeviceSpeech(createRecognizer)
    } else null

internal class AndroidOnDeviceSpeech(
    private val createRecognizer: () -> OnDeviceSpeechRecognizer,
) : CarOnDeviceSpeech {
    private var recognizer: OnDeviceSpeechRecognizer? = null

    override fun start(result: (String?) -> Unit) {
        cancel()
        val speech = createRecognizer()
        recognizer = speech
        try {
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
            speech.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            )
        } catch (e: Throwable) {
            cancel()
            throw e
        }
    }

    override fun finish() { recognizer?.stopListening() }

    override fun cancel() {
        val speech = recognizer ?: return
        recognizer = null
        try {
            runCatching { speech.cancel() }
        } finally {
            runCatching { speech.destroy() }
        }
    }
}
