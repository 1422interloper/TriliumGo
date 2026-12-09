package interloper.io.triliumgo.ui.common

import interloper.io.triliumgo.sync.SyncState
import interloper.io.triliumgo.sync.engine.SyncProgress
import interloper.io.triliumgo.sync.engine.SyncResult
import java.text.NumberFormat

/** One line describing sync, shared by the first-sync screen and the tree's status. */
fun syncStatusText(state: SyncState): String = when (state) {
    SyncState.Idle -> "Waiting to sync"
    is SyncState.Running -> when (val p = state.progress) {
        SyncProgress.Idle, SyncProgress.LoggingIn -> "Signing in…"
        is SyncProgress.Pushing -> "Sending ${count(p.sent.toLong())} of ${count(p.total.toLong())} changes…"
        is SyncProgress.Pulling ->
            if (p.estimatedTotal > 0) "Receiving changes: ${count(p.received)} of about ${count(p.estimatedTotal)}"
            else "Receiving changes: ${count(p.received)}"
        SyncProgress.Checking -> "Checking everything matches the server…"
    }
    is SyncState.Done -> when (state.result.outcome) {
        SyncResult.Outcome.SUCCESS -> "Up to date"
        SyncResult.Outcome.CONFLICTS_PENDING -> "${state.result.parkedConflicts} edits conflict with the server"
        SyncResult.Outcome.DIVERGED -> "Synced, but some notes still differ from the server"
        SyncResult.Outcome.NOT_CONVERGING -> "Sync didn't settle; it will try again"
    }
    is SyncState.Failed -> state.message
}

fun count(n: Long): String = NumberFormat.getIntegerInstance().format(n)
