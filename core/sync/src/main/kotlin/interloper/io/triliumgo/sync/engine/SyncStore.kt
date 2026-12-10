package interloper.io.triliumgo.sync.engine

import interloper.io.triliumgo.sync.protocol.EntityChangeRecord

/**
 * What the sync engine needs from local storage. The app implements this over Room; tests use an
 * in-memory version. Implementations must be safe to call from a background coroutine.
 */
public interface SyncStore {
    /** This device's instance id. Generate once (see EntityIds.newInstanceId) and keep it. */
    public suspend fun instanceId(): String

    /** Highest server entity-change id already applied. */
    public suspend fun lastSyncedPull(): Long
    public suspend fun setLastSyncedPull(id: Long)

    /** Highest local entity-change id already sent (or skipped as the server's own). */
    public suspend fun lastSyncedPush(): Long
    public suspend fun setLastSyncedPush(id: Long)

    /**
     * Local entity changes with local id greater than [afterId], oldest first, at most [limit].
     * Includes changes that came from the server (the engine filters those out); each record's
     * entity must be filled in (null only when erased), blob content as base64.
     * Leaves out entities with a parked conflict: they wait until the user resolves it.
     */
    public suspend fun outgoingChanges(afterId: Long, limit: Int): List<OutgoingChange>

    /** True if any synced local change has an id greater than [afterId], parked conflicts excepted. */
    public suspend fun hasOutgoingChangesAfter(afterId: Long): Boolean

    /** Number of conflicts parked for the user (remote change vs. unsent local edit). */
    public suspend fun parkedConflictCount(): Int

    /**
     * Applies pulled [records] in one transaction, following docs/sync-protocol.md sections 5 and 9:
     * skip known changeIds, park conflicts with unsent local edits, otherwise newest wins, and store
     * each entity change verbatim stamped with [senderInstanceId]. [newPullCursor] is saved in the
     * same transaction so a crash never applies a page twice or skips one.
     */
    public suspend fun applyIncoming(records: List<EntityChangeRecord>, senderInstanceId: String, newPullCursor: Long): ApplyResult

    /**
     * Sector hashes of local synced entity changes (TriliumHashes.sectorHashes).
     *
     * First purges blobs that no note, attachment or revision refers to, row and entity change
     * together, as Trilium's eraseUnusedBlobs does before every hash computation. Every save makes a
     * new blob, and the server drops the old one without an erased change, so a store that kept
     * them would never match the server's blob sectors. A blob only a parked server version refers
     * to is kept: the user may still choose that version.
     */
    public suspend fun sectorHashes(): Map<String, Map<String, String>>

    /** Re-queues every local entity change of one sector so it's sent again, stamped as ours. */
    public suspend fun requeueSector(entityName: String, sector: String)
}

/** A local entity change waiting to be pushed. [localId] is its id in the local entity_changes table. */
public data class OutgoingChange(val localId: Long, val record: EntityChangeRecord)

/** What happened when a page of pulled changes was applied. */
public data class ApplyResult(
    val applied: Int = 0,
    val skippedAlreadyKnown: Int = 0,
    /** Remote changes kept local because ours was newer (they'll be sent back). */
    val keptLocal: Int = 0,
    /** Remote changes held back because we have an unsent edit of the same entity. */
    val conflicts: Int = 0,
) {
    public operator fun plus(other: ApplyResult): ApplyResult = ApplyResult(
        applied + other.applied,
        skippedAlreadyKnown + other.skippedAlreadyKnown,
        keptLocal + other.keptLocal,
        conflicts + other.conflicts,
    )
}
