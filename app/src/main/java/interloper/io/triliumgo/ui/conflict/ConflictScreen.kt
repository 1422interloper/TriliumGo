package interloper.io.triliumgo.ui.conflict

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.data.db.NoteDao
import interloper.io.triliumgo.data.edit.NoteWriter
import interloper.io.triliumgo.data.sync.ParkedConflict
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.SyncManager
import interloper.io.triliumgo.ui.note.renderHtml
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

/** One side of a conflict as the screen shows it. */
data class ConflictSide(
    val title: String,
    /** Content for a note; null when there is none to show (or this side deleted it). */
    val content: String?,
    val type: String,
    val changedAt: String?,
    val deleted: Boolean = false,
)

data class ConflictView(val conflict: ParkedConflict, val phone: ConflictSide, val server: ConflictSide)

data class ConflictsUiState(
    val loading: Boolean = true,
    val conflicts: List<ConflictView> = emptyList(),
    val keepOtherAsRevision: Boolean = true,
    val working: Boolean = false,
)

@HiltViewModel
class ConflictsViewModel @Inject constructor(
    private val store: RoomSyncStore,
    private val writer: NoteWriter,
    private val noteDao: NoteDao,
    private val syncManager: SyncManager,
) : ViewModel() {
    private val _state = MutableStateFlow(ConflictsUiState())
    val state: StateFlow<ConflictsUiState> = _state

    init {
        viewModelScope.launch {
            store.observeParkedConflictCount().collect { reload() }
        }
    }

    fun setKeepOtherAsRevision(keep: Boolean) = _state.update { it.copy(keepOtherAsRevision = keep) }

    fun keep(view: ConflictView, phone: Boolean) {
        if (_state.value.working) return
        _state.update { it.copy(working = true) }
        viewModelScope.launch {
            writer.resolve(view.conflict, keepLocal = phone, keepOtherAsRevision = _state.value.keepOtherAsRevision)
            reload()
            _state.update { it.copy(working = false) }
            // Send the choice; with nothing left parked, the next sync runs its full integrity check again.
            if (_state.value.conflicts.isEmpty()) syncManager.requestSync()
        }
    }

    private suspend fun reload() {
        val views = store.parkedConflicts().map { conflict ->
            ConflictView(
                conflict = conflict,
                phone = side(conflict.local, conflict.local?.text("utcDateModified")),
                server = side(conflict.remote, conflict.remoteChangedAt),
            )
        }
        _state.update { it.copy(loading = false, conflicts = views) }
    }

    private suspend fun side(row: JsonObject?, changedAt: String?): ConflictSide {
        if (row == null) return ConflictSide("", null, "", changedAt, deleted = true)
        val protected = row.text("isProtected") == "1" || row.text("isProtected") == "true"
        val content = if (protected) null else row.text("blobId")?.let { noteDao.blobContent(it).first() }?.decodeToString()
        return ConflictSide(
            title = if (protected) "Protected note" else row.text("title") ?: row.text("name") ?: "",
            content = content,
            type = row.text("type") ?: "",
            changedAt = changedAt,
            deleted = row.text("isDeleted") == "1" || row.text("isDeleted") == "true",
        )
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
}

@Composable
fun ConflictsScreen(onDone: () -> Unit, viewModel: ConflictsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.loading, state.conflicts.isEmpty()) { if (!state.loading && state.conflicts.isEmpty()) onDone() }
    ConflictsContent(state, onDone, viewModel::setKeepOtherAsRevision, viewModel::keep)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConflictsContent(
    state: ConflictsUiState,
    onBack: () -> Unit,
    onKeepOtherAsRevision: (Boolean) -> Unit,
    onKeep: (ConflictView, phone: Boolean) -> Unit,
) {
    val view = state.conflicts.firstOrNull()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.conflicts.size > 1) "Edit conflict · 1 of ${state.conflicts.size}" else "Edit conflict") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        if (view == null) return@Scaffold
        val isNote = view.conflict.entityName == "notes"
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                if (isNote) view.phone.title.ifBlank { view.server.title } else "${view.conflict.entityName} ${view.conflict.entityId}",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                "You edited this on the phone while it also changed on the server. Trilium would quietly keep the newer one, so choose which to keep.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SideCard("This phone", view.phone, newer = isNewer(view.phone, view.server), tag = "phoneSide")
            SideCard("Server", view.server, newer = isNewer(view.server, view.phone), tag = "serverSide")
            if (isNote) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = state.keepOtherAsRevision, onCheckedChange = onKeepOtherAsRevision, modifier = Modifier.testTag("keepRevision"))
                    Text("Save the other version as a revision")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { onKeep(view, false) }, enabled = !state.working, modifier = Modifier.weight(1f).testTag("keepServer")) {
                    Text("Keep server's")
                }
                Button(onClick = { onKeep(view, true) }, enabled = !state.working, modifier = Modifier.weight(1f).testTag("keepPhone")) {
                    Text("Keep phone's")
                }
            }
        }
    }
}

@Composable
private fun SideCard(label: String, side: ConflictSide, newer: Boolean, tag: String) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val time = side.changedAt?.let(::shortTime)
            Text(
                listOfNotNull(label, time, "newer".takeIf { newer }).joinToString(" · "),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            when {
                side.deleted -> Text("Deleted", color = MaterialTheme.colorScheme.error)
                else -> {
                    Text(side.title, style = MaterialTheme.typography.titleMedium)
                    side.content?.let { content ->
                        val shown = remember(content, side.type) {
                            if (side.type == "text") renderHtml(content) else AnnotatedString(content)
                        }
                        Text(
                            shown,
                            maxLines = 12,
                            overflow = TextOverflow.Ellipsis,
                            fontFamily = if (side.type == "code") FontFamily.Monospace else null,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun isNewer(side: ConflictSide, other: ConflictSide): Boolean =
    side.changedAt != null && other.changedAt != null && side.changedAt > other.changedAt

private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)

/** Trilium's UTC timestamp as a short local date and time. */
internal fun shortTime(utc: String): String? = runCatching {
    Instant.parse(utc.replace(' ', 'T')).atZone(ZoneId.systemDefault()).format(TIME_FORMAT)
}.getOrNull()
