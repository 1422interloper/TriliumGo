package interloper.io.triliumgo.ui.tree

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.account.AccountRepository
import interloper.io.triliumgo.data.db.NoteDao
import interloper.io.triliumgo.data.db.TreeItem
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.SyncManager
import interloper.io.triliumgo.sync.SyncScheduler
import interloper.io.triliumgo.sync.SyncState
import interloper.io.triliumgo.ui.TreeRoute
import interloper.io.triliumgo.ui.common.syncStatusText
import interloper.io.triliumgo.ui.theme.SyncedGreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel(assistedFactory = TreeViewModel.Factory::class)
class TreeViewModel @AssistedInject constructor(
    @Assisted private val route: TreeRoute,
    noteDao: NoteDao,
    private val syncManager: SyncManager,
    private val accounts: AccountRepository,
    private val scheduler: SyncScheduler,
    store: RoomSyncStore,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(route: TreeRoute): TreeViewModel
    }

    val items: StateFlow<List<TreeItem>?> = noteDao.children(route.noteId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val title: StateFlow<String> = noteDao.note(route.noteId)
        .map { note -> if (route.noteId == "root") "Notes" else note?.title ?: route.title ?: "" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), route.title ?: if (route.noteId == "root") "Notes" else "")
    val sync: StateFlow<SyncState> = syncManager.state
    val conflicts: StateFlow<Int> = store.observeParkedConflictCount().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    val serverUrl: StateFlow<String?> = accounts.account.map { it?.serverUrl }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _disconnected = MutableStateFlow(false)
    val disconnected: StateFlow<Boolean> = _disconnected

    init {
        // Opening the app lands on the root: sync straight away instead of waiting for the worker.
        if (route.noteId == "root") syncManager.requestSync()
    }

    fun refresh() {
        syncManager.requestSync()
    }

    fun disconnect() {
        viewModelScope.launch {
            scheduler.cancel()
            accounts.disconnect()
            _disconnected.value = true
        }
    }
}

@Composable
fun TreeScreen(
    route: TreeRoute,
    onBack: (() -> Unit)?,
    onOpenNote: (String) -> Unit,
    onOpenChildren: (noteId: String, title: String) -> Unit,
    onReconnect: (serverUrl: String?) -> Unit,
    onDisconnected: () -> Unit,
    onNewNote: (parentNoteId: String, parentTitle: String) -> Unit,
    onOpenConflicts: () -> Unit,
    viewModel: TreeViewModel = hiltViewModel<TreeViewModel, TreeViewModel.Factory>(key = route.toString()) { it.create(route) },
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val title by viewModel.title.collectAsStateWithLifecycle()
    val sync by viewModel.sync.collectAsStateWithLifecycle()
    val serverUrl by viewModel.serverUrl.collectAsStateWithLifecycle()
    val disconnected by viewModel.disconnected.collectAsStateWithLifecycle()
    val conflicts by viewModel.conflicts.collectAsStateWithLifecycle()
    LaunchedEffect(disconnected) { if (disconnected) onDisconnected() }

    TreeContent(
        title = title,
        items = items,
        sync = sync,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onOpenNote = onOpenNote,
        onOpenChildren = onOpenChildren,
        onReconnect = { onReconnect(serverUrl) },
        onDisconnect = viewModel::disconnect,
        conflicts = conflicts,
        onNewNote = { onNewNote(route.noteId, title) },
        onOpenConflicts = onOpenConflicts,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TreeContent(
    title: String,
    items: List<TreeItem>?,
    sync: SyncState,
    onBack: (() -> Unit)?,
    onRefresh: () -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenChildren: (noteId: String, title: String) -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    conflicts: Int = 0,
    onNewNote: () -> Unit = {},
    onOpenConflicts: () -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }
    val running = sync is SyncState.Running
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    if (running) {
                        CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
                    } else {
                        IconButton(onClick = onRefresh, modifier = Modifier.testTag("refresh")) { Icon(Icons.Filled.Refresh, "Sync now") }
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("Disconnect from server") }, onClick = { menuOpen = false; onDisconnect() })
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onNewNote,
                icon = { Icon(Icons.Filled.Add, null) },
                text = { Text("New note") },
                modifier = Modifier.testTag("newNote"),
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            SyncStrip(sync, onReconnect)
            if (conflicts > 0) ConflictBanner(conflicts, onOpenConflicts)
            PullToRefreshBox(isRefreshing = running, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
                when {
                    items == null -> Unit
                    items.isEmpty() -> EmptyTree(running)
                    else -> LazyColumn(Modifier.fillMaxSize().testTag("tree")) {
                        items(items, key = { it.branchId }) { item ->
                            TreeRow(item, onOpenNote, onOpenChildren)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncStrip(sync: SyncState, onReconnect: () -> Unit) {
    val failed = sync as? SyncState.Failed
    val color = when (sync) {
        is SyncState.Failed -> MaterialTheme.colorScheme.error
        is SyncState.Done -> SyncedGreen
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                syncStatusText(sync),
                style = MaterialTheme.typography.labelMedium,
                color = color,
                modifier = Modifier.weight(1f).testTag("syncStatus"),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (failed?.needsReconnect == true) TextButton(onClick = onReconnect) { Text("Sign in again") }
        }
    }
}

@Composable
private fun ConflictBanner(count: Int, onReview: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (count == 1) "1 edit clashes with the server and needs your choice" else "$count edits clash with the server and need your choice",
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onReview, modifier = Modifier.testTag("reviewConflicts")) { Text("Review") }
        }
    }
}

@Composable
private fun TreeRow(item: TreeItem, onOpenNote: (String) -> Unit, onOpenChildren: (String, String) -> Unit) {
    val title = displayTitle(item)
    ListItem(
        modifier = Modifier.clickable { onOpenNote(item.noteId) }.testTag("row-${item.noteId}"),
        headlineContent = {
            Text(
                buildAnnotatedString {
                    item.prefix?.takeIf { it.isNotBlank() }?.let {
                        withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)) { append("$it: ") }
                    }
                    append(title)
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = typeLabel(item)?.let { { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
        leadingContent = if (item.isProtected) {
            { Icon(Icons.Filled.Lock, "Protected", tint = MaterialTheme.colorScheme.tertiary) }
        } else {
            null
        },
        trailingContent = if (item.childCount > 0) {
            {
                FilledTonalButton(
                    onClick = { onOpenChildren(item.noteId, title) },
                    modifier = Modifier.testTag("children-${item.noteId}"),
                ) {
                    Text("${item.childCount}")
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Open children", Modifier.size(18.dp))
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun EmptyTree(syncing: Boolean) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(if (syncing) "Notes appear as they arrive" else "No notes here", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.size(8.dp))
        Text(
            if (syncing) "The first sync is still running." else "Pull down to sync.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Protected titles are ciphertext until a protected session exists. */
internal fun displayTitle(item: TreeItem): String = if (item.isProtected) "Protected note" else item.title.ifBlank { "Untitled" }

internal fun typeLabel(item: TreeItem): String? = when (item.type) {
    "text" -> null
    "code" -> "Code · ${item.mime.substringAfter('/').removePrefix("x-")}"
    "book" -> "Book"
    "canvas" -> "Canvas"
    "mermaid" -> "Mermaid diagram"
    "mindMap" -> "Mind map"
    "relationMap" -> "Relation map"
    "noteMap" -> "Note map"
    "geoMap" -> "Map"
    "file" -> "File"
    "image" -> "Image"
    "search" -> "Saved search"
    "render" -> "Render"
    "webView" -> "Web view"
    "launcher" -> "Launcher"
    "doc" -> "Help page"
    "contentWidget" -> "Widget"
    else -> item.type
}
