package interloper.io.triliumgo.sync.engine

import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/**
 * A complete in-memory SyncStore that follows docs/sync-protocol.md sections 5 and 9 to the letter.
 * It is the executable specification for the Room implementation: both must behave the same.
 */
class ReferenceSyncStore(private val instanceId: String = EntityIds.newInstanceId()) : SyncStore {
    data class Key(val entityName: String, val entityId: String)
    data class Stored(val localId: Long, val change: EntityChange)
    data class Conflict(val local: Stored, val remote: EntityChangeRecord)

    val rows = LinkedHashMap<Key, JsonObject>()
    val changes = LinkedHashMap<Key, Stored>()
    val parked = LinkedHashMap<Key, Conflict>()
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
        val now = SyncAuth.utcTimestamp()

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
                parked[key] = Conflict(local, record.copy(entityChange = remote))
                result += ApplyResult(conflicts = 1)
                continue
            }

            val localDate = local?.change?.utcDateChanged
            val localFromFuture = localDate != null && localDate > now
            val remoteWins = local == null || localFromFuture ||
                (localDate != null && remote.utcDateChanged != null && localDate <= remote.utcDateChanged)

            if (remoteWins) {
                applyRow(key, remote, record.entity)
                changes[key] = Stored(nextLocalId++, remote.copy(instanceId = senderInstanceId))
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

    override suspend fun sectorHashes(): Map<String, Map<String, String>> =
        TriliumHashes.sectorHashes(
            changes.values.filter { it.change.isSynced }.map {
                TriliumHashes.HashRow(it.change.entityName, it.change.entityId, it.change.hash, it.change.isErased)
            },
        )

    override suspend fun requeueSector(entityName: String, sector: String) {
        changes.keys.filter { it.entityName == entityName && it.entityId.startsWith(sector) }.forEach(::requeue)
    }

    private fun requeue(key: Key) {
        val stored = changes[key] ?: return
        changes[key] = Stored(nextLocalId++, stored.change.copy(changeId = EntityIds.newChangeId(), instanceId = instanceId))
    }

    // ---- Local edits, as the app's repository will make them ----

    /** Saves [row] (SQLite columns) as a local change and records its entity change with our hash. */
    fun saveLocal(entityName: String, row: JsonObject, utcDateChanged: String = SyncAuth.utcTimestamp()) {
        val id = row[primaryKey(entityName)]!!.jsonPrimitive.content
        val hash = if (entityName == "blobs") blobHash(row) else EntityHashing.hash(entityName, row)
        val key = Key(entityName, id)
        rows[key] = row
        changes[key] = Stored(
            nextLocalId++,
            EntityChange(
                entityName = entityName, entityId = id, hash = hash, utcDateChanged = utcDateChanged,
                isSynced = true, componentId = SyncConstants.NO_COMPONENT, changeId = EntityIds.newChangeId(), instanceId = instanceId,
            ),
        )
    }

    /** Resolves a parked conflict by taking the server's version. */
    fun resolveKeepRemote(entityName: String, entityId: String) {
        val key = Key(entityName, entityId)
        val conflict = parked.remove(key) ?: return
        applyRow(key, conflict.remote.entityChange, conflict.remote.entity)
        changes[key] = Stored(nextLocalId++, conflict.remote.entityChange)
    }

    fun row(entityName: String, entityId: String): JsonObject? = rows[Key(entityName, entityId)]

    fun recordsOf(entityName: String): List<Pair<EntityChange, JsonObject?>> =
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

        fun blobHash(row: JsonObject): String = TriliumHashes.blobHash(
            row["blobId"]!!.jsonPrimitive.content,
            blobBytes(row),
            (row["textRepresentation"] as? JsonPrimitive)?.contentOrNull,
        )

        fun longColumn(row: JsonObject, column: String): Long? = (row[column] as? JsonPrimitive)?.longOrNull
    }
}
