package interloper.io.triliumgo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.account.AccountRepository
import interloper.io.triliumgo.sync.SyncScheduler
import interloper.io.triliumgo.ui.connect.ConnectScreen
import interloper.io.triliumgo.ui.firstsync.FirstSyncScreen
import interloper.io.triliumgo.ui.conflict.ConflictsScreen
import interloper.io.triliumgo.ui.edit.EditorScreen
import interloper.io.triliumgo.ui.edit.NewNoteScreen
import interloper.io.triliumgo.ui.note.NoteScreen
import interloper.io.triliumgo.ui.tree.TreeScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AppViewModel @Inject constructor(
    accounts: AccountRepository,
    scheduler: SyncScheduler,
) : ViewModel() {
    /** Null until we know whether a server is connected. */
    private val _start = MutableStateFlow<NavKey?>(null)
    val start: StateFlow<NavKey?> = _start

    init {
        viewModelScope.launch {
            val account = accounts.account.first()
            if (account != null) scheduler.schedule()
            _start.value = if (account == null) ConnectRoute() else TreeRoute()
        }
    }
}

@Composable
fun AppRoot(viewModel: AppViewModel = hiltViewModel()) {
    val start by viewModel.start.collectAsStateWithLifecycle()
    val first = start
    if (first == null) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
        return
    }

    val backStack = rememberNavBackStack(first)
    NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
        entryProvider = entryProvider {
            entry<ConnectRoute> { route ->
                ConnectScreen(initialUrl = route.serverUrl, onConnected = { backStack.replaceAll(FirstSyncRoute) })
            }
            entry<FirstSyncRoute> {
                FirstSyncScreen(onStartBrowsing = { backStack.replaceAll(TreeRoute()) })
            }
            entry<TreeRoute> { route ->
                TreeScreen(
                    route = route,
                    onBack = if (backStack.size > 1) ({ backStack.removeLastOrNull() }) else null,
                    onOpenNote = { backStack.add(NoteRoute(it)) },
                    onOpenChildren = { noteId, title -> backStack.add(TreeRoute(noteId, title)) },
                    onReconnect = { url -> backStack.replaceAll(ConnectRoute(url)) },
                    onDisconnected = { backStack.replaceAll(ConnectRoute()) },
                    onNewNote = { parentId, parentTitle -> backStack.add(NewNoteRoute(parentId, parentTitle)) },
                    onOpenConflicts = { backStack.add(ConflictsRoute) },
                )
            }
            entry<NoteRoute> { route ->
                NoteScreen(noteId = route.noteId, onBack = { backStack.removeLastOrNull() }, onEdit = { backStack.add(EditorRoute(route.noteId)) })
            }
            entry<EditorRoute> { route ->
                EditorScreen(noteId = route.noteId, onClose = { backStack.removeLastOrNull() })
            }
            entry<NewNoteRoute> { route ->
                NewNoteScreen(
                    route = route,
                    onClose = { backStack.removeLastOrNull() },
                    // The new note opens straight in the editor; back from there returns to the tree.
                    onCreated = { noteId ->
                        backStack.removeLastOrNull()
                        backStack.add(EditorRoute(noteId))
                    },
                )
            }
            entry<ConflictsRoute> {
                ConflictsScreen(onDone = { backStack.removeLastOrNull() })
            }
        },
    )
}

/** Swaps the whole stack for [key] without ever leaving it empty (NavDisplay needs one entry). */
private fun NavBackStack<NavKey>.replaceAll(key: NavKey) {
    add(key)
    while (size > 1) removeAt(0)
}
