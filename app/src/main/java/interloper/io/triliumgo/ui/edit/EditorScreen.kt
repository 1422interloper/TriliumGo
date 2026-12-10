package interloper.io.triliumgo.ui.edit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.mohamedrejeb.richeditor.model.HeadingStyle
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.ui.BasicRichTextEditor
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.data.db.NoteDao
import interloper.io.triliumgo.data.edit.NoteWriter
import interloper.io.triliumgo.data.edit.NoteWriter.SaveResult
import interloper.io.triliumgo.di.ApplicationScope
import interloper.io.triliumgo.sync.SyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class EditMode {
    /** The rich-text editor; only for HTML it keeps intact. */
    RICH,

    /** A text note's HTML, as text. */
    SOURCE,

    /** A code note's text. */
    CODE,
}

enum class SaveStatus { SAVED, EDITED, SAVING, FAILED }

data class EditorUiState(
    val loading: Boolean = true,
    /** Why this note can't be edited here; null when it can. */
    val unavailable: String? = null,
    val mode: EditMode = EditMode.RICH,
    /** For a text note in [EditMode.SOURCE]: whether its HTML could go back to the rich editor. */
    val richPossible: Boolean = false,
    val mime: String = "",
    val status: SaveStatus = SaveStatus.SAVED,
    /** The note changed elsewhere while it was open; saving waits for the user's choice. */
    val clash: Boolean = false,
)

@HiltViewModel(assistedFactory = EditorViewModel.Factory::class)
class EditorViewModel @AssistedInject constructor(
    @Assisted private val noteId: String,
    private val noteDao: NoteDao,
    private val writer: NoteWriter,
    private val syncManager: SyncManager,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(noteId: String): EditorViewModel
    }

    val title = TextFieldState()
    val source = TextFieldState()
    val rich = RichTextState()

    private val _state = MutableStateFlow(EditorUiState())
    val state: StateFlow<EditorUiState> = _state

    /** The blob the note held when we last loaded or saved it; a save over anything else is a clash. */
    private var base: String? = null
    private var savedTitle = ""
    private val saving = Mutex()

    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        val note = noteDao.note(noteId).first()
        val unavailable = when {
            note == null -> "This note no longer exists."
            note.isProtected -> "This note is protected. Editing protected notes comes in a later version."
            note.type != "text" && note.type != "code" -> "Editing ${note.type} notes isn't supported yet."
            else -> null
        }
        val content = note?.blobId?.let { noteDao.blobContent(it).first() }?.decodeToString()
        if (unavailable != null || note == null || content == null) {
            _state.value = EditorUiState(loading = false, unavailable = unavailable ?: "This note's content hasn't arrived yet. Sync, then try again.")
            return
        }
        base = note.blobId
        savedTitle = note.title
        title.setTextAndPlaceCursorAtEnd(note.title)
        val mode = if (note.type == "code") EditMode.CODE else if (loadRich(content)) EditMode.RICH else EditMode.SOURCE
        if (mode != EditMode.RICH) source.setTextAndPlaceCursorAtEnd(content)
        _state.value = EditorUiState(loading = false, mode = mode, richPossible = mode == EditMode.RICH, mime = note.mime)
        watchForEdits()
    }

    /** Loads [html] into the rich editor if it fits and comes back out unchanged. */
    private fun loadRich(html: String): Boolean {
        if (!TriliumHtml.fitsRichEditor(html)) return false
        rich.setHtml(html)
        return TriliumHtml.survivesRoundTrip(html, rich.toHtml())
    }

    private suspend fun watchForEdits() {
        // Both editors are read, so switching between formatted and source editing keeps autosave working;
        // which one is saved depends on the mode at the time.
        val content = snapshotFlow { rich.annotatedString to source.text.toString() }
        val titles = snapshotFlow { title.text.toString() }
        merge(content.drop(1), titles.drop(1)).collectLatest {
            _state.update { it.copy(status = SaveStatus.EDITED) }
            delay(AUTOSAVE_DELAY_MS)
            save().join()
        }
    }

    /** Saves now in the app's scope, so closing the editor never cuts a save short. */
    fun save(): Job {
        val draft = Draft(title.text.toString(), currentContent())
        return appScope.launch { saving.withLock { write(draft) } }
    }

    private suspend fun write(draft: Draft) {
        if (_state.value.clash || _state.value.unavailable != null || _state.value.loading) return
        _state.update { it.copy(status = SaveStatus.SAVING) }
        val newTitle = draft.title.ifBlank { "Untitled" }
        if (newTitle != savedTitle && writer.rename(noteId, newTitle)) savedTitle = newTitle
        when (val result = writer.updateContent(noteId, draft.content, base)) {
            is SaveResult.Saved -> {
                base = result.blobId
                // Typing during the save leaves it edited; the next autosave picks that up.
                _state.update { if (it.status == SaveStatus.SAVING) it.copy(status = SaveStatus.SAVED) else it }
            }
            is SaveResult.ChangedElsewhere -> _state.update { it.copy(clash = true, status = SaveStatus.EDITED) }
            SaveResult.NotWritable -> _state.update { it.copy(status = SaveStatus.FAILED) }
        }
    }

    /** Clash: keep what's on screen; the version that arrived is kept as a revision. */
    fun keepMine() {
        appScope.launch {
            saving.withLock {
                writer.keepCurrentAsRevision(noteId)
                base = noteDao.note(noteId).first()?.blobId
                _state.update { it.copy(clash = false) }
            }
            withContext(Dispatchers.Main) { save() }.join()
        }
    }

    /** Clash: load the version that arrived; what's on screen is kept as a revision. */
    fun useTheirs() {
        val draft = Draft(title.text.toString(), currentContent())
        appScope.launch {
            saving.withLock {
                writer.saveAsRevision(noteId, draft.title, draft.content)
                val note = noteDao.note(noteId).first() ?: return@withLock
                val content = note.blobId?.let { noteDao.blobContent(it).first() }?.decodeToString() ?: ""
                base = note.blobId
                savedTitle = note.title
                withContext(Dispatchers.Main) {
                    title.setTextAndPlaceCursorAtEnd(note.title)
                    if (_state.value.mode == EditMode.RICH) rich.setHtml(content) else source.setTextAndPlaceCursorAtEnd(content)
                }
                _state.update { it.copy(clash = false, status = SaveStatus.SAVED) }
            }
        }
    }

    fun showSource() {
        if (_state.value.mode != EditMode.RICH) return
        source.setTextAndPlaceCursorAtEnd(TriliumHtml.fromEditor(rich.toHtml()))
        _state.update { it.copy(mode = EditMode.SOURCE, richPossible = true) }
    }

    fun showRich() {
        val html = source.text.toString()
        if (_state.value.mode != EditMode.SOURCE) return
        if (loadRich(html)) {
            _state.update { it.copy(mode = EditMode.RICH) }
        } else {
            _state.update { it.copy(richPossible = false) }
        }
    }

    /** Saves what's left, starts a sync to send it, then lets the caller leave. */
    suspend fun finish() {
        if (_state.value.status != SaveStatus.SAVED) save().join()
        syncManager.requestSync()
    }

    override fun onCleared() {
        // Left without finish(), e.g. the activity went away: save what's there anyway.
        if (_state.value.status == SaveStatus.EDITED && !_state.value.clash) {
            save()
            syncManager.requestSync()
        }
    }

    private fun currentContent(): String = when (_state.value.mode) {
        EditMode.RICH -> TriliumHtml.fromEditor(rich.toHtml())
        EditMode.SOURCE, EditMode.CODE -> source.text.toString()
    }

    private data class Draft(val title: String, val content: String)

    private companion object {
        const val AUTOSAVE_DELAY_MS = 1_500L
    }
}

@Composable
fun EditorScreen(
    noteId: String,
    onClose: () -> Unit,
    viewModel: EditorViewModel = hiltViewModel<EditorViewModel, EditorViewModel.Factory>(key = noteId) { it.create(noteId) },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    // Once only: a second back press while saving must not also close the screen underneath.
    val close: () -> Unit = {
        if (!closing) {
            closing = true
            scope.launch { viewModel.finish(); onClose() }
        }
    }
    BackHandler(onBack = close)
    EditorContent(
        state = state,
        title = viewModel.title,
        source = viewModel.source,
        rich = viewModel.rich,
        onDone = close,
        onShowSource = viewModel::showSource,
        onShowRich = viewModel::showRich,
        onKeepMine = viewModel::keepMine,
        onUseTheirs = viewModel::useTheirs,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorContent(
    state: EditorUiState,
    title: TextFieldState,
    source: TextFieldState,
    rich: RichTextState,
    onDone: () -> Unit,
    onShowSource: () -> Unit,
    onShowRich: () -> Unit,
    onKeepMine: () -> Unit,
    onUseTheirs: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = {
                    Text(statusText(state), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("saveStatus"))
                },
                actions = {
                    if (state.mode != EditMode.CODE && state.unavailable == null && !state.loading) {
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "More") }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                if (state.mode == EditMode.RICH) {
                                    DropdownMenuItem(text = { Text("Edit HTML source") }, onClick = { menuOpen = false; onShowSource() })
                                } else {
                                    DropdownMenuItem(
                                        text = { Text(if (state.richPossible) "Back to formatted editing" else "Formatted editing isn't available for this note") },
                                        enabled = state.richPossible,
                                        onClick = { menuOpen = false; onShowRich() },
                                    )
                                }
                            }
                        }
                    }
                    FilledTonalButton(onClick = onDone, modifier = Modifier.padding(end = 8.dp).testTag("done")) { Text("Done") }
                },
            )
        },
        bottomBar = { if (state.mode == EditMode.RICH && state.unavailable == null && !state.loading) FormatBar(rich) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.unavailable != null -> Card(
                    Modifier.padding(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                ) { Text(state.unavailable, Modifier.padding(16.dp).testTag("unavailable")) }
                else -> {
                    val onSurface = MaterialTheme.colorScheme.onSurface
                    BasicTextField(
                        state = title,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).testTag("title"),
                        textStyle = MaterialTheme.typography.headlineSmall.copy(color = onSurface),
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    )
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    Body(state, source, rich)
                }
            }
        }
    }

    if (state.clash) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Changed on another device") },
            text = {
                Text("This note changed somewhere else while you were editing it. Whichever version you keep, the other one is saved as a revision.")
            },
            confirmButton = { TextButton(onClick = onKeepMine, modifier = Modifier.testTag("keepMine")) { Text("Keep mine") } },
            dismissButton = { TextButton(onClick = onUseTheirs) { Text("Use theirs") } },
        )
    }
}

@Composable
private fun Body(state: EditorUiState, source: TextFieldState, rich: RichTextState) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val cursor = SolidColor(MaterialTheme.colorScheme.primary)
    val modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)
    when (state.mode) {
        EditMode.RICH -> BasicRichTextEditor(
            state = rich,
            modifier = modifier.testTag("richEditor"),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = onSurface),
            cursorBrush = cursor,
        )
        EditMode.SOURCE, EditMode.CODE -> {
            if (state.mode == EditMode.SOURCE) {
                Text(
                    "HTML source" + if (!state.richPossible) " · this note has formatting the phone editor can't keep yet" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, end = 20.dp),
                )
            } else {
                Text(state.mime, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp))
            }
            BasicTextField(
                state = source,
                modifier = modifier.horizontalScroll(rememberScrollState()).testTag("sourceEditor"),
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = MaterialTheme.typography.bodyMedium.fontSize, color = onSurface),
                cursorBrush = cursor,
            )
        }
    }
}

/** The formatting row from the design board: headings, emphasis, code and lists. */
@Composable
private fun FormatBar(rich: RichTextState) {
    val span = rich.currentSpanStyle
    val heading = rich.currentHeadingStyle
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FormatButton("H", "Heading", heading != HeadingStyle.Normal, TextStyle(fontWeight = FontWeight.Bold)) {
                rich.setHeadingStyle(
                    when (heading) {
                        HeadingStyle.Normal -> HeadingStyle.H2
                        HeadingStyle.H2 -> HeadingStyle.H3
                        else -> HeadingStyle.Normal
                    },
                )
            }
            FormatButton("B", "Bold", span.fontWeight == FontWeight.Bold, TextStyle(fontWeight = FontWeight.Bold)) {
                rich.toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold))
            }
            FormatButton("I", "Italic", span.fontStyle == FontStyle.Italic, TextStyle(fontStyle = FontStyle.Italic)) {
                rich.toggleSpanStyle(SpanStyle(fontStyle = FontStyle.Italic))
            }
            FormatButton("U", "Underline", span.textDecoration?.contains(TextDecoration.Underline) == true, TextStyle(textDecoration = TextDecoration.Underline)) {
                rich.toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.Underline))
            }
            FormatButton("S", "Strikethrough", span.textDecoration?.contains(TextDecoration.LineThrough) == true, TextStyle(textDecoration = TextDecoration.LineThrough)) {
                rich.toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
            }
            FormatButton("</>", "Inline code", rich.isCodeSpan, TextStyle(fontFamily = FontFamily.Monospace)) { rich.toggleCodeSpan() }
            FormatButton("•", "Bulleted list", rich.isUnorderedList, TextStyle(fontWeight = FontWeight.Bold)) { rich.toggleUnorderedList() }
            FormatButton("1.", "Numbered list", rich.isOrderedList, TextStyle()) { rich.toggleOrderedList() }
        }
    }
}

@Composable
private fun FormatButton(label: String, description: String, active: Boolean, style: TextStyle, onClick: () -> Unit) {
    IconToggleButton(
        checked = active,
        onCheckedChange = { onClick() },
        // Screen readers say "Bold" rather than "B".
        modifier = Modifier.testTag("format-$description").semantics { contentDescription = description },
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleMedium.merge(style),
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

internal fun statusText(state: EditorUiState): String = when {
    state.loading -> "Opening…"
    state.unavailable != null -> "Can't edit"
    else -> when (state.status) {
        SaveStatus.SAVED -> "Saved on this phone"
        SaveStatus.EDITED -> "Edited"
        SaveStatus.SAVING -> "Saving…"
        SaveStatus.FAILED -> "Couldn't save: the note is gone or protected"
    }
}
