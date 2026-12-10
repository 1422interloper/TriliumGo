package interloper.io.triliumgo.ui.edit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.data.edit.NoteWriter
import interloper.io.triliumgo.ui.NewNoteRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A note type the phone can create and then edit. */
enum class NewNoteType(val label: String, val type: String) { TEXT("Text", "text"), CODE("Code", "code") }

/** Code languages offered for a new code note, as Trilium's MIME types. */
val CODE_LANGUAGES: List<Pair<String, String>> = listOf(
    "Plain text" to "text/plain",
    "Markdown" to "text/x-markdown",
    "Kotlin" to "text/x-kotlin",
    "Python" to "text/x-python",
    "JavaScript" to "application/javascript;env=frontend",
    "JSON" to "application/json",
    "Shell" to "text/x-sh",
    "SQL" to "text/x-sql",
)

data class NewNoteUiState(
    val type: NewNoteType = NewNoteType.TEXT,
    val codeMime: String = "text/plain",
    val creating: Boolean = false,
    /** Set once created: the editor opens on it. */
    val createdNoteId: String? = null,
    val error: String? = null,
)

@HiltViewModel(assistedFactory = NewNoteViewModel.Factory::class)
class NewNoteViewModel @AssistedInject constructor(
    @Assisted private val route: NewNoteRoute,
    private val writer: NoteWriter,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(route: NewNoteRoute): NewNoteViewModel
    }

    val title = TextFieldState()
    private val _state = MutableStateFlow(NewNoteUiState())
    val state: StateFlow<NewNoteUiState> = _state

    fun setType(type: NewNoteType) = _state.update { it.copy(type = type) }
    fun setCodeMime(mime: String) = _state.update { it.copy(codeMime = mime) }

    fun create() {
        val current = _state.value
        if (current.creating) return
        _state.update { it.copy(creating = true, error = null) }
        viewModelScope.launch {
            val (type, mime) = when (current.type) {
                NewNoteType.TEXT -> "text" to "text/html"
                NewNoteType.CODE -> "code" to current.codeMime
            }
            runCatching { writer.createNote(route.parentNoteId, title.text.toString().trim().ifBlank { "New note" }, type, mime, "") }
                .onSuccess { id -> _state.update { it.copy(creating = false, createdNoteId = id) } }
                .onFailure { _state.update { it.copy(creating = false, error = "Couldn't create the note: the parent note is gone.") } }
        }
    }
}

@Composable
fun NewNoteScreen(
    route: NewNoteRoute,
    onClose: () -> Unit,
    onCreated: (noteId: String) -> Unit,
    viewModel: NewNoteViewModel = hiltViewModel<NewNoteViewModel, NewNoteViewModel.Factory>(key = route.toString()) { it.create(route) },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.createdNoteId) { state.createdNoteId?.let(onCreated) }
    NewNoteContent(route.parentTitle, viewModel.title, state, onClose, viewModel::setType, viewModel::setCodeMime, viewModel::create)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NewNoteContent(
    parentTitle: String,
    title: TextFieldState,
    state: NewNoteUiState,
    onClose: () -> Unit,
    onType: (NewNoteType) -> Unit,
    onCodeMime: (String) -> Unit,
    onCreate: () -> Unit,
) {
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text("New note") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Cancel") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            OutlinedTextField(state = title, label = { Text("Title") }, placeholder = { Text("New note") },
                modifier = Modifier.fillMaxWidth().testTag("newTitle"))
            Section("Create in") { FilterChip(selected = true, onClick = {}, label = { Text(parentTitle) }) }
            Section("Type") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NewNoteType.entries.forEach { type ->
                        FilterChip(selected = state.type == type, onClick = { onType(type) }, label = { Text(type.label) },
                            modifier = Modifier.testTag("type-${type.type}"))
                    }
                }
                Text(
                    "Canvas, Mermaid, mind maps and the other types can't be edited on the phone yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.type == NewNoteType.CODE) {
                Section("Language") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CODE_LANGUAGES.forEach { (label, mime) ->
                            FilterChip(selected = state.codeMime == mime, onClick = { onCodeMime(mime) }, label = { Text(label) })
                        }
                    }
                }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = onCreate, enabled = !state.creating, modifier = Modifier.fillMaxWidth().testTag("create")) {
                Text("Create ${state.type.label.lowercase()} note")
            }
        }
    }
}

@Composable
private fun Section(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}
