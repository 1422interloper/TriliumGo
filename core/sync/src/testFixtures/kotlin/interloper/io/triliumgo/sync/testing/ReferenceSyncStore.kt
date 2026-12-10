package interloper.io.triliumgo.sync.testing

import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.engine.ApplyResult
import interloper.io.triliumgo.sync.engine.OutgoingChange
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Clock
import java.util.Base64

/**
 * A complete in-memory SyncStore that follows docs/sync-protocol.md sections 5 and 9 to the letter.
 * It is the executable specification for the Room implementation: both pass [SyncStoreContract]
 * and [TriliumServerContract].
 */
class ReferenceSyncStore(
    private val instanceId: String = EntityIds.newInstanceId(),
    private val clock: Clock = Clock.systemUTC(),
) : TestSyncStore {
    private data class Key(val entityName: String, val entityId: String)
    private data class Stored(val localId: Long, val change: EntityChange)

    private val rows = LinkedHashMap<Key, JsonObject>()
    private val changes = LinkedHashMap<Key, Stored>()
    private val parked = LinkedHashMap<Key, EntityChangeRecord>()
    private var nextLocalId = 1L
    private var lastPull = 0L
    private var lastPush = 0L

    override suspend fun instanceId() = instanceId
    override suspend fun lastSyncedPull() = lastPull
    override suspend fun setLastSyncedPull(id: Long) { lastPull = id }
    override suspend fun lastSyncedPush() = lastPush
    override suspend fun setLastSyncedPush(id: Long) { lastPush = id }
    override suspend fun parkedConflictCount() = parked.size

    override suspend fun outgoingChanges(afterId: Long, limit: Int): List<OutgoingChange> =
        changes.entries.asSequence()
            .filter { (key, stored) -> stored.localId > afterId && stored.change.isSynced && key !in parked }
            .sortedBy { it.value.localId }
            .take(limit)
            .map { (key, stored) -> OutgoingChange(stored.localId, EntityChangeRecord(stored.change, if (stored.change.isErased) null else rows[key])) }
            .toList()

    override suspend fun hasOutgoingChangesAfter(afterId: Long) = outgoingChanges(afterId, 1).isNotEmpty()

    override suspend fun applyIncoming(records: List<EntityChangeRecord>, senderInstanceId: String, newPullCursor: Long): ApplyResult {
        var result = ApplyResult()
        val knownChangeIds = changes.values.mapNotNullTo(HashSet()) { it.change.changeId }
        val now = SyncAuth.utcTimestamp(clock)

        for (record in records) {
            val incoming = record.entityChange
            if (incoming.changeId != null && incoming.changeId in knownChangeIds) {
                result += ApplyResult(skippedAlreadyKnown = 1)
                continue
            }
            if (incoming.entityName == "options" && record.entity == null) continue // device-local option

            val key = Key(incoming.entityName, incoming.entityId)
            val remote = incoming.utcDateChanged?.takeIf { it > now }?.let { incoming.copy(utcDateChanged = now) } ?: incoming
            val local = changes[key]

            // Trilium Go addition: an unsent local edit of the same entity is a conflict for the user.
            val localIsUnsent = local != null && local.localId > lastPush && local.change.instanceId == instanceId
            if (localIsUnsent && incoming.entityName != SyncConstants.NOTE_REORDERING && local.change.hash != remote.hash) {
                parked[key] = EntityChangeRecord(remote.copy(instanceId = senderInstanceId), record.entity)
                result += ApplyResult(conflicts = 1)
                continue
            }

            val localDate = local?.change?.utcDateChanged
            val localFromFuture = localDate != null && localDate > now
            val remoteWins = local == null || localFromFuture ||
                (localDate != null && remote.utcDateChanged != null && localDate <= remote.utcDateChanged)

            if (remoteWins) {
                applyRow(key, remote, record.entity)
                store(key, remote.copy(instanceId = senderInstanceId))
                result += ApplyResult(applied = 1)
            } else if (local.change.hash != remote.hash || local.change.isErased != remote.isErased) {
                requeue(key) // ours is newer: send it again
                result += ApplyResult(keptLocal = 1)
            }
        }
        lastPull = newPullCursor
        return result
    }

    private fun applyRow(key: Key, change: EntityChange, entity: JsonObject?) {
        when {
            change.entityName == SyncConstants.NOTE_REORDERING -> entity?.forEach { (branchId, position) ->
                val branchKey = Key("branches", branchId)
                rows[branchKey]?.let { rows[branchKey] = JsonObject(it + ("notePosition" to position)) }
            }
            change.isErased -> rows.remove(key)
            entity != null -> rows[key] = entity
        }
    }

    override suspend fun sectorHashes(): Map<String, Map<String, String>> {
        eraseUnusedBlobs()
        return TriliumHashes.sectorHashes(
            changes.values.filter { it.change.isSynced }.map {
                TriliumHashes.HashRow(it.change.entityName, it.change.entityId, it.change.hash, it.change.isErased)
            },
        )
    }

    private fun eraseUnusedBlobs() {
        val used = rows.filterKeys { it.entityName in BLOB_OWNERS }.values.mapNotNull(::blobIdOf).toMutableSet()
        parked.values.mapNotNullTo(used) { it.entity?.let(::blobIdOf) }
        rows.keys.filter { it.entityName == "blobs" && it.entityId !in used }.forEach {
            rows.remove(it)
            changes.remove(it)
        }
    }

    private fun blobIdOf(row: JsonObject): String? = (row["blobId"] as? JsonPrimitive)?.contentOrNull

    override suspend fun requeueSector(entityName: String, sector: String) {
        changes.keys.filter { it.entityName == entityName && it.entityId.startsWith(sector) }.forEach { requeue(it) }
    }

    private fun store(key: Key, change: EntityChange) {
        changes[key] = Stored(nextLocalId++, change)
    }

    private fun requeue(key: Key, utcDateChanged: String? = null) {
        val stored = changes[key] ?: return
        store(key, stored.change.copy(
            changeId = EntityIds.newChangeId(),
            instanceId = instanceId,
            utcDateChanged = utcDateChanged ?: stored.change.utcDateChanged,
        ))
    }

    // ---- Local edits ----

    override suspend fun saveLocal(entityName: String, row: JsonObject, utcDateChanged: String) {
        val id = row[primaryKey(entityName)]!!.jsonPrimitive.content
        val hash = if (entityName == "blobs") blobHash(row) else EntityHashing.hash(entityName, row)
        val key = Key(entityName, id)
        rows[key] = row
        store(key, EntityChange(
            entityName = entityName, entityId = id, hash = hash, utcDateChanged = utcDateChanged,
            isSynced = true, componentId = SyncConstants.NO_COMPONENT, changeId = EntityIds.newChangeId(), instanceId = instanceId,
        ))
    }

    override suspend fun resolveKeepRemote(entityName: String, entityId: String) {
        val key = Key(entityName, entityId)
        val remote = parked.remove(key) ?: return
        applyRow(key, remote.entityChange, remote.entity)
        store(key, remote.entityChange)
    }

    override suspend fun resolveKeepLocal(entityName: String, entityId: String) {
        val key = Key(entityName, entityId)
        parked.remove(key) ?: return
        requeue(key, utcDateChanged = SyncAuth.utcTimestamp(clock))
    }

    override suspend fun row(entityName: String, entityId: String): JsonObject? = rows[Key(entityName, entityId)]

    override suspend fun recordsOf(entityName: String): List<Pair<EntityChange, JsonObject?>> =
        changes.filterKeys { it.entityName == entityName }.map { (key, stored) -> stored.change to rows[key] }

    companion object {
        fun primaryKey(entityName: String) = when (entityName) {
            "notes" -> "noteId"
            "branches" -> "branchId"
            "attributes" -> "attributeId"
            "revisions" -> "revisionId"
            "attachments" -> "attachmentId"
            "blobs" -> "blobId"
            "options" -> "name"
            "etapi_tokens" -> "etapiTokenId"
            else -> error("Unknown entity $entityName")
        }

        /** Blob content in a synced row is base64 of the bytes (empty or null for none). */
        fun blobBytes(row: JsonObject): ByteArray {
            val content = (row["content"] as? JsonPrimitive)?.contentOrNull ?: return ByteArray(0)
            return Base64.getDecoder().decode(content)
        }

        /** Tables whose rows point at a blob. */
        val BLOB_OWNERS = setOf("notes", "attachments", "revisions")

        fun blobHash(row: JsonObject): String = TriliumHashes.blobHash(
            row["blobId"]!!.jsonPrimitive.content,
            blobBytes(row),
            (row["textRepresentation"] as? JsonPrimitive)?.contentOrNull,
        )
    }
}
