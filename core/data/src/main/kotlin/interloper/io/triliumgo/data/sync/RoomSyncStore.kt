package interloper.io.triliumgo.data.sync

import androidx.room.withTransaction
import interloper.io.triliumgo.data.db.EntityChangeRow
import interloper.io.triliumgo.data.db.ParkedConflictRow
import interloper.io.triliumgo.data.db.SyncRow
import interloper.io.triliumgo.data.db.SyncStateRow
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.sync.RowMapping.text
import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.engine.ApplyResult
import interloper.io.triliumgo.sync.engine.OutgoingChange
import interloper.io.triliumgo.sync.engine.SyncStore
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import interloper.io.triliumgo.sync.protocol.SyncJson
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import java.time.Clock

/**
 * The SyncStore the app uses, on Room. Behaves exactly like the reference store in
 * core/sync's test fixtures: both pass SyncStoreContract and TriliumServerContract.
 */
public class RoomSyncStore(
    private val db: TriliumDatabase,
    private val clock: Clock = Clock.systemUTC(),
) : SyncStore {
    private val dao = db.syncDao()

    override suspend fun instanceId(): String = db.withTransaction {
        dao.state(INSTANCE_ID) ?: EntityIds.newInstanceId().also { dao.putState(SyncStateRow(INSTANCE_ID, it)) }
    }

    override suspend fun lastSyncedPull(): Long = dao.state(LAST_PULL)?.toLong() ?: 0
    override suspend fun setLastSyncedPull(id: Long): Unit = dao.putState(SyncStateRow(LAST_PULL, id.toString()))
    override suspend fun lastSyncedPush(): Long = dao.state(LAST_PUSH)?.toLong() ?: 0
    override suspend fun setLastSyncedPush(id: Long): Unit = dao.putState(SyncStateRow(LAST_PUSH, id.toString()))

    override suspend fun parkedConflictCount(): Int = dao.parkedCount()

    /** For the sync status badge. */
    public fun observeParkedConflictCount(): Flow<Int> = dao.observeParkedCount()

    override suspend fun outgoingChanges(afterId: Long, limit: Int): List<OutgoingChange> = db.withTransaction {
        dao.outgoing(afterId, limit).map { row ->
            val entity = if (row.isErased) null else wireRow(row.entityName, row.entityId)
            OutgoingChange(row.localId, EntityChangeRecord(RowMapping.toChange(row), entity))
        }
    }

    override suspend fun hasOutgoingChangesAfter(afterId: Long): Boolean = dao.outgoing(afterId, 1).isNotEmpty()

    override suspend fun applyIncoming(records: List<EntityChangeRecord>, senderInstanceId: String, newPullCursor: Long): ApplyResult =
        db.withTransaction {
            val instanceId = instanceId()
            val lastPush = lastSyncedPush()
            val now = SyncAuth.utcTimestamp(clock)
            val known = records.mapNotNull { it.entityChange.changeId }.chunked(SQL_CHUNK).flatMapTo(HashSet()) { dao.knownChangeIds(it) }
            var result = ApplyResult()

            for (record in records) {
                val incoming = record.entityChange
                if (incoming.changeId != null && incoming.changeId in known) {
                    result += ApplyResult(skippedAlreadyKnown = 1)
                    continue
                }
                if (incoming.entityName == "options" && record.entity == null) continue // device-local option

                val remote = incoming.utcDateChanged?.takeIf { it > now }?.let { incoming.copy(utcDateChanged = now) } ?: incoming
                val local = dao.change(incoming.entityName, incoming.entityId)

                // Trilium Go addition: an unsent local edit of the same entity is a conflict for the user.
                val localIsUnsent = local != null && local.localId > lastPush && local.instanceId == instanceId
                if (localIsUnsent && incoming.entityName != SyncConstants.NOTE_REORDERING && local.hash != remote.hash) {
                    park(remote.copy(instanceId = senderInstanceId), record.entity)
                    result += ApplyResult(conflicts = 1)
                    continue
                }

                val localDate = local?.utcDateChanged
                val remoteDate = remote.utcDateChanged
                val localFromFuture = localDate != null && localDate > now
                val remoteWins = local == null || localFromFuture ||
                    (localDate != null && remoteDate != null && localDate <= remoteDate)

                if (remoteWins) {
                    applyRow(remote, record.entity)
                    dao.putChange(RowMapping.toRow(remote.copy(instanceId = senderInstanceId)))
                    result += ApplyResult(applied = 1)
                } else if (local.hash != remote.hash || local.isErased != remote.isErased) {
                    requeue(local, instanceId) // ours is newer: send it again
                    result += ApplyResult(keptLocal = 1)
                }
            }
            setLastSyncedPull(newPullCursor)
            result
        }

    override suspend fun sectorHashes(): Map<String, Map<String, String>> = db.withTransaction {
        eraseUnusedBlobs()
        TriliumHashes.sectorHashes(dao.hashRows().map { TriliumHashes.HashRow(it.entityName, it.entityId, it.hash, it.isErased) })
    }

    /**
     * Deletes [blobId] and its entity change if nothing refers to it any more, as Trilium does when
     * content is replaced. The change is removed, not marked erased: the server does the same with
     * its copy, so a blob replaced before it was ever sent is never sent at all.
     */
    public suspend fun deleteBlobIfUnused(blobId: String): Unit = db.withTransaction {
        if (dao.isBlobReferenced("\"blobId\":\"$blobId\"")) return@withTransaction
        dao.deleteBlob(blobId)
        dao.deleteBlobChanges(listOf(blobId))
    }

    private suspend fun eraseUnusedBlobs() {
        val used = dao.blobReferences().mapTo(HashSet()) { it.substringBefore('"') }
        dao.blobIds().filterNot { it in used }.chunked(SQL_CHUNK).forEach {
            dao.deleteBlobs(it)
            dao.deleteBlobChanges(it)
        }
    }

    override suspend fun requeueSector(entityName: String, sector: String): Unit = db.withTransaction {
        val instanceId = instanceId()
        dao.changesInSector(entityName, sector).forEach { requeue(it, instanceId) }
    }

    // ---- Local edits ----

    /**
     * Saves [row] (Trilium's SQLite columns; blob content as base64) as a local edit and records its
     * entity change with our hash, ready to push.
     */
    public suspend fun saveLocal(entityName: String, row: JsonObject, utcDateChanged: String = SyncAuth.utcTimestamp(clock)): Unit =
        db.withTransaction {
            val key = requireNotNull(RowMapping.primaryKey(entityName)) { "Unknown entity $entityName" }
            val entityId = requireNotNull(row.text(key)) { "$entityName row without $key" }
            val hash = if (entityName == "blobs") {
                TriliumHashes.blobHash(entityId, RowMapping.blobBytes(row), row.text("textRepresentation"))
            } else {
                EntityHashing.hash(entityName, row)
            }
            writeRow(entityName, entityId, row)
            dao.putChange(
                EntityChangeRow(
                    entityName = entityName, entityId = entityId, hash = hash, isErased = false, utcDateChanged = utcDateChanged,
                    isSynced = true, componentId = SyncConstants.NO_COMPONENT, changeId = EntityIds.newChangeId(), instanceId = instanceId(),
                ),
            )
        }

    /** The row in its wire shape, or null if there is none (or it was erased). */
    public suspend fun row(entityName: String, entityId: String): JsonObject? = wireRow(entityName, entityId)

    /** The note's revisions (rows in Trilium's shape), oldest first. */
    public suspend fun revisions(noteId: String): List<JsonObject> =
        dao.rowsContaining("revisions", "\"noteId\":\"$noteId\"").map(RowMapping::parse)
            .filter { it.text("noteId") == noteId }
            .sortedBy { it.text("utcDateCreated") }

    /** Conflicts waiting for the user: our version and the server's, side by side. */
    public suspend fun parkedConflicts(): List<ParkedConflict> = db.withTransaction {
        dao.allParked().map { parked ->
            ParkedConflict(
                entityName = parked.entityName,
                entityId = parked.entityId,
                local = wireRow(parked.entityName, parked.entityId),
                remote = parked.remoteEntity?.let(RowMapping::parse),
                remoteChangedAt = SyncJson.decodeFromString(EntityChange.serializer(), parked.remoteChange).utcDateChanged,
            )
        }
    }

    /** Resolves a parked conflict by taking the server's version. */
    public suspend fun resolveKeepRemote(entityName: String, entityId: String): Unit = db.withTransaction {
        val parked = dao.parked(entityName, entityId) ?: return@withTransaction
        dao.deleteParked(entityName, entityId)
        val remote = SyncJson.decodeFromString(EntityChange.serializer(), parked.remoteChange)
        applyRow(remote, parked.remoteEntity?.let(RowMapping::parse))
        dao.putChange(RowMapping.toRow(remote))
    }

    /** Resolves a parked conflict by keeping ours; it is re-sent dated now so the server takes it. */
    public suspend fun resolveKeepLocal(entityName: String, entityId: String): Unit = db.withTransaction {
        dao.parked(entityName, entityId) ?: return@withTransaction
        dao.deleteParked(entityName, entityId)
        val local = dao.change(entityName, entityId) ?: return@withTransaction
        requeue(local, instanceId(), utcDateChanged = SyncAuth.utcTimestamp(clock))
    }

    /** Every stored change of [entityName] with its wire row; for tests and diagnostics. */
    internal suspend fun recordsOf(entityName: String): List<Pair<EntityChange, JsonObject?>> = db.withTransaction {
        dao.changesOf(entityName).map { RowMapping.toChange(it) to if (it.isErased) null else wireRow(it.entityName, it.entityId) }
    }

    // ---- Internals ----

    private suspend fun park(remote: EntityChange, entity: JsonObject?) {
        dao.putParked(
            ParkedConflictRow(
                entityName = remote.entityName,
                entityId = remote.entityId,
                remoteChange = SyncJson.encodeToString(EntityChange.serializer(), remote),
                remoteEntity = entity?.toString(),
            ),
        )
    }

    /** Records [change] again as a new change, so it is pushed (again). */
    private suspend fun requeue(change: EntityChangeRow, instanceId: String, utcDateChanged: String? = null) {
        dao.putChange(
            change.copy(
                localId = 0,
                changeId = EntityIds.newChangeId(),
                instanceId = instanceId,
                utcDateChanged = utcDateChanged ?: change.utcDateChanged,
            ),
        )
    }

    private suspend fun applyRow(change: EntityChange, entity: JsonObject?) {
        when {
            change.entityName == SyncConstants.NOTE_REORDERING -> entity?.forEach { (branchId, position) ->
                val branch = dao.rowJson("branches", branchId)?.let(RowMapping::parse) ?: return@forEach
                writeRow("branches", branchId, JsonObject(branch + ("notePosition" to position)))
            }
            change.isErased -> deleteRow(change.entityName, change.entityId)
            entity != null -> writeRow(change.entityName, change.entityId, entity)
        }
    }

    private suspend fun writeRow(entityName: String, entityId: String, row: JsonObject) {
        if (entityName == "blobs") {
            dao.putBlob(RowMapping.toBlobRow(entityId, row))
            return
        }
        dao.putRow(SyncRow(entityName, entityId, row.toString()))
        when (entityName) {
            "notes" -> RowMapping.toNote(row)?.let { dao.putNote(it) }
            "branches" -> RowMapping.toBranch(row)?.let { dao.putBranch(it) }
            "attributes" -> RowMapping.toAttribute(row)?.let { dao.putAttribute(it) }
        }
    }

    private suspend fun deleteRow(entityName: String, entityId: String) {
        when (entityName) {
            "blobs" -> dao.deleteBlob(entityId)
            "notes" -> dao.deleteNote(entityId)
            "branches" -> dao.deleteBranch(entityId)
            "attributes" -> dao.deleteAttribute(entityId)
        }
        if (entityName != "blobs") dao.deleteRow(entityName, entityId)
    }

    private suspend fun wireRow(entityName: String, entityId: String): JsonObject? =
        if (entityName == "blobs") {
            dao.blob(entityId)?.let(RowMapping::fromBlobRow)
        } else {
            dao.rowJson(entityName, entityId)?.let(RowMapping::parse)
        }

    private companion object {
        const val INSTANCE_ID = "instanceId"
        const val LAST_PULL = "lastSyncedPull"
        const val LAST_PUSH = "lastSyncedPush"

        /** Below SQLite's 999 bound-parameter limit on older Android versions. */
        const val SQL_CHUNK = 500
    }
}

/** A pulled change that collides with an unsent local edit, for the conflict screen. */
public data class ParkedConflict(
    val entityName: String,
    val entityId: String,
    /** Our version; null if we erased it. */
    val local: JsonObject?,
    /** The server's version; null if it was erased there. */
    val remote: JsonObject?,
    val remoteChangedAt: String?,
)
