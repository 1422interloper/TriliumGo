package interloper.io.triliumgo.sync.testing

import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.engine.SyncStore
import interloper.io.triliumgo.sync.protocol.EntityChange
import kotlinx.serialization.json.JsonObject

/**
 * A SyncStore plus the local operations the shared tests need. Rows are in their wire shape:
 * the SQLite columns as JSON, with blob content as base64.
 */
interface TestSyncStore : SyncStore {
    /** Saves [row] as a local edit and records its entity change with our hash. */
    suspend fun saveLocal(entityName: String, row: JsonObject, utcDateChanged: String = SyncAuth.utcTimestamp())

    suspend fun row(entityName: String, entityId: String): JsonObject?

    /** Every stored entity change of [entityName] with its row (null when erased or missing). */
    suspend fun recordsOf(entityName: String): List<Pair<EntityChange, JsonObject?>>

    /** Resolves a parked conflict by taking the server's version. */
    suspend fun resolveKeepRemote(entityName: String, entityId: String)

    /** Resolves a parked conflict by keeping ours; it is re-sent as the newest change. */
    suspend fun resolveKeepLocal(entityName: String, entityId: String)
}
