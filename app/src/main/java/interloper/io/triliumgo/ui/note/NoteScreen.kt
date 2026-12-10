package interloper.io.triliumgo.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.data.db.AttributeEntity
import interloper.io.triliumgo.data.db.NoteDao
import interloper.io.triliumgo.data.db.NoteEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = NoteViewModel.Factory::class)
class NoteViewModel @AssistedInject constructor(
    @Assisted noteId: String,
    noteDao: NoteDao,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(noteId: String): NoteViewModel
    }

    val note: StateFlow<NoteEntity?> = noteDao.note(noteId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val attributes: StateFlow<List<AttributeEntity>> =
        noteDao.attributes(noteId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Content as text; null while it hasn't arrived. Trilium stores text and code notes as UTF-8. */
    val content: StateFlow<String?> = noteDao.note(noteId)
        .flatMapLatest { note -> note?.blobId?.let(noteDao::blobContent) ?: flowOf(null) }
        .map { bytes -> bytes?.toString(Charsets.UTF_8) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

@Composable
fun NoteScreen(
    noteId: String,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    viewModel: NoteViewModel = hiltViewModel<NoteViewModel, NoteViewModel.Factory>(key = noteId) { it.create(noteId) },
) {
    val note by viewModel.note.collectAsStateWithLifecycle()
    val attributes by viewModel.attributes.collectAsStateWithLifecycle()
    val content by viewModel.content.collectAsStateWithLifecycle()
    NoteContent(note, attributes, content, onBack, onEdit)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NoteContent(note: NoteEntity?, attributes: List<AttributeEntity>, content: String?, onBack: () -> Unit, onEdit: () -> Unit = {}) {
    val title = when {
        note == null -> ""
        note.isProtected -> "Protected note"
        else -> note.title.ifBlank { "Untitled" }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
        floatingActionButton = {
            if (note != null && isEditable(note) && content != null) {
                ExtendedFloatingActionButton(
                    onClick = onEdit,
                    icon = { Icon(Icons.Filled.Edit, null) },
                    text = { Text("Edit") },
                    modifier = Modifier.testTag("edit"),
                )
            }
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val visible = attributes.filterNot { it.name.startsWith("internal") }
            if (visible.isNotEmpty() && note?.isProtected != true) {
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        visible.forEach { AssistChip(onClick = {}, label = { Text(attributeLabel(it)) }) }
                    }
                }
            }
            item { if (note != null) Body(note, content) }
        }
    }
}

@Composable
private fun Body(note: NoteEntity, content: String?) {
    when {
        note.isProtected -> Notice("This note is protected. Opening protected notes comes in a later version of Trilium Go.")
        content == null -> Notice("This note's content hasn't arrived yet. It will appear after the next sync.")
        note.type == "text" -> {
            val text = remember(content) { renderHtml(content) }
            SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("noteText")) }
        }
        note.type == "code" -> Box(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
                .horizontalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            SelectionContainer {
                Text(content, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("noteCode"))
            }
        }
        else -> Notice("Viewing ${note.type} notes isn't supported yet. Open it in Trilium on the desktop or web.")
    }
}

@Composable
private fun Notice(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Text(text, Modifier.padding(16.dp).testTag("notice"), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Trilium's HTML as styled text, without the blank line the last paragraph would leave. */
internal fun renderHtml(html: String): AnnotatedString {
    val text = AnnotatedString.fromHtml(html)
    return text.subSequence(0, text.text.trimEnd().length)
}

/** Text and code notes can be edited on the phone, unless protected. */
internal fun isEditable(note: NoteEntity): Boolean = !note.isProtected && (note.type == "text" || note.type == "code")

internal fun attributeLabel(attribute: AttributeEntity): String {
    val sigil = if (attribute.type == "relation") "~" else "#"
    return if (attribute.type == "label" && attribute.value.isNotEmpty()) "$sigil${attribute.name}=${attribute.value}" else "$sigil${attribute.name}"
}
