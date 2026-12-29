package io.happyclaw.android

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.happyclaw.kit.HappyClawJson
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString

private val Context.voiceNoteDataStore by preferencesDataStore("car-voice-notes")

/** Private to the signed-in account and workspace. Drafts are never replayed automatically. */
internal class VoiceNoteDrafts(
    private val data: DataStore<Preferences>, server: String, userId: String, workspace: String,
) {
    private val key = stringPreferencesKey(HappyClawJson.encodeToString(listOf(server, userId, workspace)))
    private fun read(prefs: Preferences): List<String> = prefs[key]?.let { HappyClawJson.decodeFromString<List<String>>(it) }.orEmpty()

    val notes = data.data.map(::read).catch {
        if (it is IOException || it is IllegalArgumentException) emit(emptyList()) else throw it
    }

    suspend fun append(text: String) {
        require(text.isNotBlank())
        data.edit { prefs -> prefs[key] = HappyClawJson.encodeToString(listOf(text) + read(prefs)) }
    }
}

@Composable
private fun rememberVoiceNoteDrafts(state: AppState): VoiceNoteDrafts? {
    val user = state.currentUser?.id?.takeIf { it.isNotBlank() } ?: return null
    val ws = state.data.selectedWorkspaceJid ?: return null
    if (state.isDemo || state.serverURL.isBlank()) return null
    val context = LocalContext.current.applicationContext
    return remember(context, state.serverURL, user, ws) {
        VoiceNoteDrafts(context.voiceNoteDataStore, state.serverURL, user, ws)
    }
}

@Composable
internal fun VoiceNoteDraftList(state: AppState) {
    val drafts = rememberVoiceNoteDrafts(state) ?: return
    key(drafts) {
        val notes by drafts.notes.collectAsState(initial = emptyList())
        if (notes.isNotEmpty()) {
            Text(stringResource(R.string.car_note_drafts), style = MaterialTheme.typography.titleLarge)
            notes.forEach { note ->
                PaperCard(Modifier.fillMaxWidth()) { SelectionContainer { Text(note) } }
            }
        }
    }
}

@Composable
internal fun rememberVoiceNote(state: AppState, store: WorkflowStore, platforms: PlatformStore): () -> Unit {
    val drafts = rememberVoiceNoteDrafts(state)
    val workspace = state.data.selectedWorkspaceJid
    val identity = state.identity
    return key(identity, workspace) {
        rememberCarDictation(store, state.composerKey(), saveNote = { text ->
            if (workspace != null) platforms.saveVoiceNote(workspace, identity, text) { checkNotNull(drafts).append(it) }
        }, keyboard = {})
    }
}

@Composable
internal fun VoiceNoteButton(enabled: Boolean, start: () -> Unit) {
    Button(onClick = start, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 96.dp, minHeight = 56.dp),
        contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text(stringResource(R.string.car_note), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun VoiceNoteConfirmation(text: String, seconds: Int, demo: Boolean, undo: () -> Unit, save: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(if (demo) R.string.car_note_demo_countdown else R.string.car_note_countdown, seconds),
            style = MaterialTheme.typography.titleLarge)
        Text(text, Modifier.weight(1f, fill = false).heightIn(max = 200.dp).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.headlineSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = undo, modifier = Modifier.weight(1.2f).heightIn(min = 80.dp),
                contentPadding = PaddingValues(8.dp)) {
                Text(stringResource(R.string.car_note_undo), style = MaterialTheme.typography.headlineMedium)
            }
            OutlinedButton(onClick = save, modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                contentPadding = PaddingValues(4.dp)) {
                Text(stringResource(R.string.car_note_save), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
