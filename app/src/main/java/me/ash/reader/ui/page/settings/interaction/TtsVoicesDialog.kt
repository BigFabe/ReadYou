package me.ash.reader.ui.page.settings.interaction

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.ash.reader.R
import me.ash.reader.infrastructure.preference.TtsVoice
import me.ash.reader.ui.component.base.ClipboardTextField
import me.ash.reader.ui.component.base.RYDialog

private const val NEW_VOICE = -1

/**
 * Lists the configured voices of a cloud text-to-speech engine and lets the user add, edit and
 * remove them.
 *
 * @param voiceIdHint placeholder of the voice ID field, telling where to find IDs
 * @param onLoadFromServer replaces the list with the server's voices; null if the engine can't
 * @param loading whether voices are being loaded from the server
 * @param message a note or error about loading voices
 */
@Composable
fun TtsVoicesDialog(
    visible: Boolean,
    voices: List<TtsVoice>,
    voiceIdHint: String,
    onVoicesChange: (List<TtsVoice>) -> Unit,
    onDismissRequest: () -> Unit,
    onLoadFromServer: (() -> Unit)? = null,
    loading: Boolean = false,
    message: String? = null,
) {
    // Index of the voice being edited, NEW_VOICE for a new one, null when the editor is closed.
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    val nameState = rememberTextFieldState()
    val idState = rememberTextFieldState()

    fun openEditor(index: Int) {
        val voice = voices.getOrNull(index)
        nameState.setTextAndPlaceCursorAtEnd(voice?.name.orEmpty())
        idState.setTextAndPlaceCursorAtEnd(voice?.id.orEmpty())
        editingIndex = index
    }

    RYDialog(
        visible = visible && editingIndex == null,
        onDismissRequest = onDismissRequest,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = stringResource(R.string.tts_voices), modifier = Modifier.weight(1f))
                if (onLoadFromServer != null) {
                    IconButton(enabled = !loading, onClick = onLoadFromServer) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.tts_load_voices),
                        )
                    }
                }
            }
        },
        text = {
            Column {
                if (loading) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
                    )
                }
                if (message != null) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
                if (voices.isEmpty() && !loading) {
                    Text(text = stringResource(R.string.tts_voices_empty))
                } else {
                    LazyColumn {
                        itemsIndexed(voices) { index, voice ->
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .clip(MaterialTheme.shapes.large)
                                        .clickable { openEditor(index) }
                                        .padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = voice.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = voice.id,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.outline,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        onVoicesChange(voices.filterIndexed { i, _ -> i != index })
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Delete,
                                        contentDescription = stringResource(R.string.delete),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { openEditor(NEW_VOICE) }) {
                Text(text = stringResource(R.string.tts_add_voice))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(text = stringResource(R.string.done)) }
        },
    )

    val isValid = nameState.text.isNotBlank() && idState.text.isNotBlank()
    fun save() {
        val index = editingIndex ?: return
        if (!isValid) return
        val voice = TtsVoice(nameState.text.toString().trim(), idState.text.toString().trim())
        onVoicesChange(
            if (index == NEW_VOICE) voices + voice
            else voices.mapIndexed { i, old -> if (i == index) voice else old }
        )
        editingIndex = null
    }

    RYDialog(
        visible = visible && editingIndex != null,
        onDismissRequest = { editingIndex = null },
        title = {
            Text(
                text =
                    stringResource(
                        if (editingIndex == NEW_VOICE) R.string.tts_add_voice
                        else R.string.tts_edit_voice
                    )
            )
        },
        text = {
            Column {
                ClipboardTextField(
                    state = nameState,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = stringResource(R.string.tts_voice_name_hint),
                )
                ClipboardTextField(
                    state = idState,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = voiceIdHint,
                    autoFocus = false,
                    onConfirm = { save() },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = isValid, onClick = { save() }) {
                Text(text = stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = { editingIndex = null }) {
                Text(text = stringResource(R.string.cancel))
            }
        },
    )
}
