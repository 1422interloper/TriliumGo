package interloper.io.triliumgo.ui.firstsync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import interloper.io.triliumgo.data.db.NoteDao
import interloper.io.triliumgo.sync.SyncManager
import interloper.io.triliumgo.sync.SyncState
import interloper.io.triliumgo.sync.engine.SyncProgress
import interloper.io.triliumgo.ui.common.count
import interloper.io.triliumgo.ui.common.syncStatusText
import interloper.io.triliumgo.ui.theme.SyncedGreen
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class FirstSyncViewModel @Inject constructor(
    private val syncManager: SyncManager,
    noteDao: NoteDao,
) : ViewModel() {
    val sync: StateFlow<SyncState> = syncManager.state
    val noteCount: StateFlow<Int> = noteDao.noteCount().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    init {
        retry()
    }

    fun retry() {
        syncManager.requestSync()
    }
}

@Composable
fun FirstSyncScreen(onStartBrowsing: () -> Unit, viewModel: FirstSyncViewModel = hiltViewModel()) {
    val sync by viewModel.sync.collectAsStateWithLifecycle()
    val notes by viewModel.noteCount.collectAsStateWithLifecycle()
    FirstSyncContent(sync, notes, onStartBrowsing, viewModel::retry)
}

@Composable
fun FirstSyncContent(sync: SyncState, noteCount: Int, onStartBrowsing: () -> Unit, onRetry: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Setting up your notes", style = MaterialTheme.typography.headlineMedium)
            Text(
                "The first sync downloads your whole Trilium history once. After that, only changes move.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        when (sync) {
                            is SyncState.Done -> Icon(Icons.Filled.CheckCircle, null, tint = SyncedGreen)
                            is SyncState.Failed -> Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error)
                            else -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        }
                        Spacer(Modifier.size(12.dp))
                        Text(syncStatusText(sync), style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("status"))
                    }
                    val pulling = (sync as? SyncState.Running)?.progress as? SyncProgress.Pulling
                    if (pulling != null && pulling.estimatedTotal > 0) {
                        LinearProgressIndicator(
                            progress = { (pulling.received.toFloat() / pulling.estimatedTotal).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        "${count(noteCount.toLong())} notes on this phone",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("noteCount"),
                    )
                }
            }

            if (sync is SyncState.Failed) {
                OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
            }

            Spacer(Modifier.weight(1f))
            Button(onClick = onStartBrowsing, modifier = Modifier.fillMaxWidth().height(52.dp).testTag("startBrowsing")) {
                Text("Start browsing")
            }
            Text(
                "Notes appear as they arrive. Sync carries on in the background.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
    }
}
