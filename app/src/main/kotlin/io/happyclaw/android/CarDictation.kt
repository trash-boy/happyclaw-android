package io.happyclaw.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

/** Uses the host's foreground speech UI only. No microphone permission or background listener. */
@Composable
internal fun rememberCarDictation(store: WorkflowStore, target: String?, keyboard: () -> Unit): () -> Unit {
    if (LocalActivityResultRegistryOwner.current == null) return keyboard
    val context = LocalContext.current
    fun notify(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    // Save both generation and original composer key across low-memory activity recreation
    // so a session switch while the speech UI is open can never append into the new session.
    var pendingGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val currentTarget by rememberUpdatedState(target)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val generation = pendingGeneration
        val originalTarget = pendingTarget
        pendingGeneration = null
        pendingTarget = null
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val words = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        when {
            words.isNullOrBlank() -> notify(R.string.car_voice_empty)
            generation == null || originalTarget == null || originalTarget != currentTarget ||
                !store.appendDictation(originalTarget, generation, words) ->
                notify(R.string.car_voice_changed)
        }
    }
    fun fallback() {
        pendingGeneration = null
        pendingTarget = null
        keyboard()
        notify(R.string.car_voice_unavailable)
    }
    return {
        val activeTarget = currentTarget
        if (activeTarget != null && pendingGeneration == null) {
            pendingGeneration = store.generation
            pendingTarget = activeTarget
            val localeTag = Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" } ?: "zh-CN"
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.car_voice_prompt))
            try {
                launcher.launch(request)
            } catch (_: ActivityNotFoundException) {
                fallback()
            } catch (_: SecurityException) {
                fallback()
            }
        }
    }
}
