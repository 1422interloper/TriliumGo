package interloper.io.triliumgo.sync.engine

import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.net.SyncHttpClient
import interloper.io.triliumgo.sync.protocol.LoginResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs the sync loop against one server: login, pull, push, pull, finished, integrity check,
 * repeated until nothing is left (docs/sync-protocol.md section 11).
 *
 * Trilium's own client pushes first. We pull first so an unsent local edit meets the server's
 * competing change while it is still unsent, and the store can park the conflict for the user
 * instead of the newer timestamp silently winning on the server.
 *
 * @param documentSecret from the sync seed (kept in the Keystore by the app)
 * @param syncVersion the version to log in with: the server's own version, after the user has
 *   accepted it if it's untested (see SyncVersionSupport)
 * @param maxBlobContentSize larger blobs arrive as stubs and are fetched when opened; null for all
 */
public class SyncEngine(
    private val client: SyncHttpClient,
    private val store: SyncStore,
    private val documentSecret: String,
    private val syncVersion: Int,
    private val maxBlobContentSize: Long? = null,
) {
    private val mutex = Mutex()
    private val _progress = MutableStateFlow<SyncProgress>(SyncProgress.Idle)

    /** Live progress, for the sync chip and the first-sync screen. */
    public val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    /** Runs one full sync. Concurrent calls wait for the running one instead of overlapping. */
    public suspend fun sync(): SyncResult = mutex.withLock {
        try {
            runRounds().also { _progress.value = SyncProgress.Idle }
        } catch (e: Exception) {
            _progress.value = SyncProgress.Idle
            throw e
        }
    }

    private suspend fun runRounds(): SyncResult {
        val sectorAttempts = HashMap<Pair<String, String>, Int>()
        val unresolved = LinkedHashSet<Pair<String, String>>()
        var totals = SyncResult()
        var rounds = 0

        while (true) {
            if (++rounds > SyncConstants.MAX_ROUNDS) {
                return totals.copy(rounds = rounds - 1, outcome = SyncResult.Outcome.NOT_CONVERGING)
            }

            val session = login()
            val pulledBefore = pull(session)
            val pushed = push(session)
            // Moves the cursor past the changes we just pushed (the server skips them for us).
            val pulledAfter = if (pushed > 0) pull(session) else ApplyResult()
            client.finished()

            totals = totals.copy(
                rounds = rounds,
                pushed = totals.pushed + pushed,
                pulled = totals.pulled + pulledBefore + pulledAfter,
            )

            // With conflicts parked, our side deliberately differs from the server's: skip the
            // integrity check until the user has resolved them.
            if (store.parkedConflictCount() > 0) break

            _progress.value = SyncProgress.Checking
            val check = checkIntegrity(sectorAttempts)
            unresolved += check.gaveUp
            if (!check.runAnotherRound) break
        }

        val parked = store.parkedConflictCount()
        val outcome = when {
            unresolved.isNotEmpty() -> SyncResult.Outcome.DIVERGED
            parked > 0 -> SyncResult.Outcome.CONFLICTS_PENDING
            else -> SyncResult.Outcome.SUCCESS
        }
        return totals.copy(outcome = outcome, unresolvedSectors = unresolved.toList(), parkedConflicts = parked)
    }

    private suspend fun login(): LoginResponse {
        _progress.value = SyncProgress.LoggingIn
        val session = client.login(documentSecret, syncVersion)
        // If the server was restored to an older state, start pulling from what it has.
        if (store.lastSyncedPull() > session.maxEntityChangeId) store.setLastSyncedPull(session.maxEntityChangeId)
        return session
    }

    /** Sends local changes in batches; returns how many were sent. */
    private suspend fun push(session: LoginResponse): Int {
        val instanceId = store.instanceId()
        var cursor = store.lastSyncedPush()
        var sent = 0

        while (true) {
            val batch = store.outgoingChanges(cursor, SyncConstants.PUSH_BATCH_SIZE)
            if (batch.isEmpty()) break

            // Changes stamped with the server's id came from the server: skip them but move past.
            val toSend = batch.filter { it.record.entityChange.instanceId != session.instanceId }
            if (toSend.isNotEmpty()) {
                _progress.value = SyncProgress.Pushing(sent, sent + toSend.size)
                val records = toSend.map { change ->
                    val ec = change.record.entityChange
                    change.record.copy(
                        entityChange = ec.copy(
                            instanceId = ec.instanceId ?: instanceId,
                            componentId = ec.componentId ?: SyncConstants.NO_COMPONENT,
                        ),
                    )
                }
                client.update(records, instanceId)
                sent += records.size
            }

            cursor = batch.last().localId
            store.setLastSyncedPush(cursor)
        }
        return sent
    }

    /** Pulls and applies pages until caught up. */
    private suspend fun pull(session: LoginResponse): ApplyResult {
        val instanceId = store.instanceId()
        var total = ApplyResult()
        var pulledSoFar = 0L

        while (true) {
            val cursor = store.lastSyncedPull()
            val page = client.changed(instanceId, cursor, maxBlobContentSize)
            pulledSoFar += page.entityChanges.size
            _progress.value = SyncProgress.Pulling(pulledSoFar, pulledSoFar + page.outstandingPullCount)

            // Caught up: nothing new and the cursor didn't move.
            if (page.entityChanges.isEmpty() && page.lastEntityChangeId == cursor) break

            // Save the cursor even for an empty page: the server may have skipped our own changes.
            total += store.applyIncoming(page.entityChanges, session.instanceId, page.lastEntityChangeId)

            if (page.outstandingPullCount <= 0) break
        }
        return total
    }

    private data class CheckOutcome(val runAnotherRound: Boolean, val gaveUp: List<Pair<String, String>>)

    private suspend fun checkIntegrity(attempts: MutableMap<Pair<String, String>, Int>): CheckOutcome {
        val remote = client.check()

        // Only compare when both sides have exchanged everything; otherwise go round again.
        if (store.lastSyncedPull() < remote.maxEntityChangeId) return CheckOutcome(true, emptyList())
        if (store.hasOutgoingChangesAfter(store.lastSyncedPush())) return CheckOutcome(true, emptyList())

        val diverged = TriliumHashes.divergedSectors(store.sectorHashes(), remote.entityHashes)
        val retry = mutableListOf<Pair<String, String>>()
        val gaveUp = mutableListOf<Pair<String, String>>()
        for (sector in diverged) {
            val count = (attempts[sector] ?: 0) + 1
            attempts[sector] = count
            when {
                count < SyncConstants.MAX_SECTOR_ATTEMPTS -> retry += sector
                count == SyncConstants.MAX_SECTOR_ATTEMPTS -> gaveUp += sector
            }
        }

        if (retry.isNotEmpty()) {
            client.checkEntityChanges()
            for ((entityName, sector) in retry) {
                store.requeueSector(entityName, sector)
                client.queueSector(entityName, sector)
            }
        }
        return CheckOutcome(retry.isNotEmpty(), gaveUp)
    }
}

/** Where a running sync is up to. */
public sealed interface SyncProgress {
    public data object Idle : SyncProgress
    public data object LoggingIn : SyncProgress
    public data class Pushing(val sent: Int, val total: Int) : SyncProgress
    public data class Pulling(val received: Long, val estimatedTotal: Long) : SyncProgress
    public data object Checking : SyncProgress
}

/** Result of one [SyncEngine.sync] run. */
public data class SyncResult(
    val outcome: Outcome = Outcome.SUCCESS,
    val rounds: Int = 0,
    val pushed: Int = 0,
    val pulled: ApplyResult = ApplyResult(),
    /** Sectors still different from the server after the maximum attempts. */
    val unresolvedSectors: List<Pair<String, String>> = emptyList(),
    /** Conflicts waiting for the user (screen 14). */
    val parkedConflicts: Int = 0,
) {
    public enum class Outcome {
        SUCCESS,

        /** Synced, except edits that conflict with the server; they wait for the user. */
        CONFLICTS_PENDING,

        /** Some sectors still differ from the server after the maximum attempts. */
        DIVERGED,
        NOT_CONVERGING,
    }
}
