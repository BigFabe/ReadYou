package me.ash.reader.ui.page.settings.interaction

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.ash.reader.R
import me.ash.reader.infrastructure.android.OpenAiTts
import me.ash.reader.infrastructure.preference.CloudTtsPreference
import me.ash.reader.infrastructure.preference.FishAudioPreference
import me.ash.reader.infrastructure.preference.LocalSettings
import me.ash.reader.infrastructure.preference.OpenAiTtsPreference
import me.ash.reader.infrastructure.preference.TtsEnginePreference
import me.ash.reader.infrastructure.preference.TtsVoice
import me.ash.reader.ui.component.base.ClipboardTextField
import me.ash.reader.ui.component.base.RYDialog
import me.ash.reader.ui.component.base.RadioDialog
import me.ash.reader.ui.component.base.RadioDialogOption
import me.ash.reader.ui.component.base.Subtitle
import me.ash.reader.ui.page.settings.SettingItem

/** The "Read aloud" section of the usage settings: engine choice and its configuration. */
@Composable
fun ReadAloudSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = LocalSettings.current
    val engine = settings.ttsEngine
    var engineDialogVisible by remember { mutableStateOf(false) }

    Subtitle(
        modifier = Modifier.padding(horizontal = 24.dp),
        text = stringResource(R.string.read_aloud),
    )
    SettingItem(
        title = stringResource(R.string.tts_engine),
        desc = engine.toDesc(context),
        onClick = { engineDialogVisible = true },
    ) {}

    when (engine) {
        TtsEnginePreference.System -> {}
        TtsEnginePreference.FishAudio -> {
            val config = settings.fishAudio
            fun update(new: FishAudioPreference) = new.put(context, scope)

            TextSettingItem(
                title = stringResource(R.string.tts_api_key),
                value = config.apiKey,
                desc =
                    if (config.apiKey.isBlank()) stringResource(R.string.fish_audio_api_key_desc)
                    else stringResource(R.string.tts_api_key_set),
                placeholder = stringResource(R.string.fish_audio_api_key_desc),
                isPassword = true,
                onValueChange = { update(config.copy(apiKey = it)) },
            )
            VoicesSettingItem(
                voices = config.voices,
                voiceIdHint = stringResource(R.string.fish_audio_voice_id_hint),
                onVoicesChange = { update(config.copy(voices = it)) },
            )
            ChoiceSettingItem(
                title = stringResource(R.string.tts_model),
                options = FishAudioPreference.models,
                selected = config.model,
                label = { it },
                onSelect = { update(config.copy(model = it)) },
            )
            SpeedAndParallelSettingItems(
                config = config,
                onSpeedChange = { update(config.copy(speed = it)) },
                onParallelRequestsChange = { update(config.copy(parallelRequests = it)) },
            )
        }

        TtsEnginePreference.OpenAiCompatible -> {
            val config = settings.openAiTts
            val latestConfig by rememberUpdatedState(config)
            var loadingModelVoices by remember { mutableStateOf(false) }
            // The model whose voices are being fetched; a later model change supersedes it.
            var voicesRequestedFor by remember { mutableStateOf<String?>(null) }
            fun update(new: OpenAiTtsPreference) = new.put(context, scope)

            TextSettingItem(
                title = stringResource(R.string.tts_endpoint),
                value = config.endpoint,
                desc = config.endpoint.ifBlank { stringResource(R.string.tts_endpoint_missing) },
                placeholder = stringResource(R.string.tts_endpoint_hint),
                onValueChange = { update(config.copy(endpoint = it)) },
            )
            TextSettingItem(
                title = stringResource(R.string.tts_api_key),
                value = config.apiKey,
                desc =
                    if (config.apiKey.isBlank()) stringResource(R.string.tts_api_key_optional)
                    else stringResource(R.string.tts_api_key_set),
                placeholder = stringResource(R.string.tts_api_key_optional),
                isPassword = true,
                allowEmpty = true,
                onValueChange = { update(config.copy(apiKey = it)) },
            )
            ServerModelSettingItem(
                config = config,
                onModelChange = { model ->
                    val changed = config.copy(model = model)
                    update(changed)
                    // Voices depend on the model: replace them with the new model's. This may first
                    // load the model on the server, which can take a while.
                    loadingModelVoices = true
                    voicesRequestedFor = model
                    scope.launch {
                        val discovered = runCatching { OpenAiTts.fetchVoices(changed) }.getOrNull()
                        if (voicesRequestedFor != model) return@launch
                        loadingModelVoices = false
                        if (discovered == null) return@launch
                        // The saved settings may not reflect the model change yet.
                        val current = latestConfig.takeIf { it.model == model } ?: changed
                        // Keep hand-entered voices on servers that list none; drop the old model's
                        // voices on servers that tie them to the loaded model.
                        if (discovered.voices.isNotEmpty() || discovered.modelNotLoaded) {
                            update(
                                current.copy(voices = mergeVoices(current.voices, discovered.voices))
                            )
                        }
                    }
                },
            )
            VoicesSettingItem(
                voices = config.voices,
                voiceIdHint = stringResource(R.string.tts_voice_id_hint),
                onVoicesChange = { update(config.copy(voices = it)) },
                discover = if (config.isConfigured) ({ OpenAiTts.fetchVoices(config) }) else null,
                loadingElsewhere = loadingModelVoices,
            )
            SpeedAndParallelSettingItems(
                config = config,
                onSpeedChange = { update(config.copy(speed = it)) },
                onParallelRequestsChange = { update(config.copy(parallelRequests = it)) },
            )
            ChoiceSettingItem(
                title = stringResource(R.string.tts_max_chunk_length),
                description = stringResource(R.string.tts_max_chunk_length_desc),
                options = CloudTtsPreference.maxChunkLengthOptions,
                selected = config.maxChunkLength,
                label = { pluralStringResource(R.plurals.tts_characters, it, it) },
                onSelect = { update(config.copy(maxChunkLength = it)) },
            )
        }
    }

    RadioDialog(
        visible = engineDialogVisible,
        title = stringResource(R.string.tts_engine),
        options =
            TtsEnginePreference.values.map {
                RadioDialogOption(text = it.toDesc(context), selected = it == engine) {
                    it.put(context, scope)
                }
            },
        onDismissRequest = { engineDialogVisible = false },
    )
}

@Composable
private fun SpeedAndParallelSettingItems(
    config: CloudTtsPreference,
    onSpeedChange: (Float) -> Unit,
    onParallelRequestsChange: (Int) -> Unit,
) {
    ChoiceSettingItem(
        title = stringResource(R.string.tts_speed),
        options = CloudTtsPreference.speeds,
        selected = config.speed,
        label = { it.toSpeedLabel() },
        onSelect = onSpeedChange,
    )
    ChoiceSettingItem(
        title = stringResource(R.string.tts_parallel_requests),
        description = stringResource(R.string.tts_parallel_requests_desc),
        options = CloudTtsPreference.parallelRequestOptions,
        selected = config.parallelRequests,
        label = { it.toParallelRequestsLabel() },
        onSelect = onParallelRequestsChange,
    )
}

/** Server voices replacing [current], keeping names the user gave to the same IDs. */
private fun mergeVoices(current: List<TtsVoice>, fromServer: List<TtsVoice>): List<TtsVoice> =
    fromServer.map { voice -> current.find { it.id == voice.id }?.let { voice.copy(name = it.name) } ?: voice }

/**
 * @param discover loads the server's voices; when set, they are loaded automatically while the
 *   list is empty and on request
 * @param loadingElsewhere voices are being loaded outside this item, e.g. after a model change
 */
@Composable
private fun VoicesSettingItem(
    voices: List<TtsVoice>,
    voiceIdHint: String,
    onVoicesChange: (List<TtsVoice>) -> Unit,
    discover: (suspend () -> OpenAiTts.VoiceDiscovery)? = null,
    loadingElsewhere: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialogVisible by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun loadFromServer() {
        val load = discover ?: return
        loading = true
        message = null
        scope.launch {
            try {
                val result = load()
                if (result.voices.isNotEmpty()) onVoicesChange(mergeVoices(voices, result.voices))
                message =
                    when {
                        result.modelNotLoaded ->
                            context.getString(R.string.tts_voices_model_not_loaded)
                        result.voices.isEmpty() ->
                            context.getString(R.string.tts_voices_none_on_server)
                        else -> null
                    }
            } catch (e: Exception) {
                message = context.getString(R.string.tts_voices_load_failed, e.message ?: e.toString())
            } finally {
                loading = false
            }
        }
    }

    SettingItem(
        title = stringResource(R.string.tts_voices),
        desc =
            if (loadingElsewhere) stringResource(R.string.tts_voices_loading)
            else voices.joinToString { it.name }.ifBlank { stringResource(R.string.tts_voice_default) },
        onClick = {
            message = null
            dialogVisible = true
            if (voices.isEmpty() && !loadingElsewhere) loadFromServer()
        },
    ) {}
    TtsVoicesDialog(
        visible = dialogVisible,
        voices = voices,
        voiceIdHint = voiceIdHint,
        onVoicesChange = onVoicesChange,
        onDismissRequest = { dialogVisible = false },
        onLoadFromServer = if (discover != null) ::loadFromServer else null,
        loading = loading || loadingElsewhere,
        message = message,
    )
}

/**
 * The model setting of the OpenAI-compatible engine: the server's speech models to pick from, the
 * server default, and a field for any other model ID.
 */
@Composable
private fun ServerModelSettingItem(config: OpenAiTtsPreference, onModelChange: (String) -> Unit) {
    var dialogVisible by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val otherState = rememberTextFieldState()

    SettingItem(
        title = stringResource(R.string.tts_model),
        desc = config.model.ifBlank { stringResource(R.string.tts_model_server_default) },
        onClick = {
            otherState.setTextAndPlaceCursorAtEnd("")
            dialogVisible = true
        },
    ) {}

    LaunchedEffect(dialogVisible) {
        if (!dialogVisible || !config.isConfigured) return@LaunchedEffect
        models = null
        error = null
        try {
            models = OpenAiTts.fetchModels(config)
        } catch (e: Exception) {
            models = emptyList()
            error = e.message ?: e.toString()
        }
    }

    fun select(model: String) {
        dialogVisible = false
        if (model != config.model) onModelChange(model)
    }

    RYDialog(
        visible = dialogVisible,
        onDismissRequest = { dialogVisible = false },
        title = { Text(text = stringResource(R.string.tts_model)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (models == null && config.isConfigured) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
                }
                error?.let {
                    Text(
                        text = stringResource(R.string.tts_models_load_failed, it),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
                val options = listOf("") + models.orEmpty() + listOf(config.model)
                for (model in options.distinct()) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .clip(MaterialTheme.shapes.extraLarge)
                                .selectable(selected = model == config.model) { select(model) }
                                .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = model == config.model,
                            onClick = null,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        Text(
                            text = model.ifBlank { stringResource(R.string.tts_model_server_default) },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                ClipboardTextField(
                    state = otherState,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = stringResource(R.string.tts_model_other),
                    autoFocus = false,
                    onConfirm = { if (it.isNotBlank()) select(it.trim()) },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = otherState.text.isNotBlank(),
                onClick = { select(otherState.text.toString().trim()) },
            ) {
                Text(text = stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = { dialogVisible = false }) {
                Text(text = stringResource(R.string.cancel))
            }
        },
    )
}

/** A setting showing [options] in a radio dialog. */
@Composable
private fun <T> ChoiceSettingItem(
    title: String,
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    description: String? = null,
) {
    var dialogVisible by remember { mutableStateOf(false) }
    SettingItem(title = title, desc = label(selected), onClick = { dialogVisible = true }) {}
    RadioDialog(
        visible = dialogVisible,
        title = title,
        description = description,
        options =
            options.map { option ->
                RadioDialogOption(text = label(option), selected = option == selected) {
                    onSelect(option)
                }
            },
        onDismissRequest = { dialogVisible = false },
    )
}

/**
 * A setting edited in a text field dialog.
 *
 * @param allowEmpty whether an empty value can be saved, e.g. to fall back to a default
 */
@Composable
private fun TextSettingItem(
    title: String,
    value: String,
    desc: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    isPassword: Boolean = false,
    allowEmpty: Boolean = false,
) {
    var dialogVisible by remember { mutableStateOf(false) }
    val state = rememberTextFieldState()
    SettingItem(
        title = title,
        desc = desc,
        onClick = {
            state.setTextAndPlaceCursorAtEnd(value)
            dialogVisible = true
        },
    ) {}

    val canConfirm = allowEmpty || state.text.isNotBlank()
    fun confirm() {
        if (!canConfirm) return
        onValueChange(state.text.toString().trim())
        dialogVisible = false
    }

    RYDialog(
        visible = dialogVisible,
        onDismissRequest = { dialogVisible = false },
        title = { Text(text = title) },
        text = {
            ClipboardTextField(
                state = state,
                modifier = Modifier.fillMaxWidth(),
                placeholder = placeholder,
                isPassword = isPassword,
                onConfirm = { confirm() },
            )
        },
        confirmButton = {
            TextButton(enabled = canConfirm, onClick = { confirm() }) {
                Text(text = stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = { dialogVisible = false }) {
                Text(text = stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun Int.toParallelRequestsLabel(): String =
    if (this == 1) stringResource(R.string.tts_parallel_requests_off)
    else pluralStringResource(R.plurals.tts_parallel_requests_count, this, this)

private fun Float.toSpeedLabel(): String = if (this % 1f == 0f) "${toInt()}×" else "$this×"
