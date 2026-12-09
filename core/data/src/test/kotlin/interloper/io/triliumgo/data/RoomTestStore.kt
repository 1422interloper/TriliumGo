package interloper.io.triliumgo.data

import androidx.test.core.app.ApplicationProvider
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.engine.SyncStore
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.testing.TestSyncStore
import kotlinx.serialization.json.JsonObject

/** Lets the shared contracts in core/sync's test fixtures drive a RoomSyncStore. */
class RoomTestStore(val db: TriliumDatabase, val store: RoomSyncStore = RoomSyncStore(db)) : TestSyncStore, SyncStore by store {
    override suspend fun saveLocal(entityName: String, row: JsonObject, utcDateChanged: String) = store.saveLocal(entityName, row, utcDateChanged)
    override suspend fun row(entityName: String, entityId: String) = store.row(entityName, entityId)
    override suspend fun recordsOf(entityName: String): List<Pair<EntityChange, JsonObject?>> = store.recordsOf(entityName)
    override suspend fun resolveKeepRemote(entityName: String, entityId: String) = store.resolveKeepRemote(entityName, entityId)
    override suspend fun resolveKeepLocal(entityName: String, entityId: String) = store.resolveKeepLocal(entityName, entityId)

    companion object {
        private val open = mutableListOf<TriliumDatabase>()

        fun inMemory(): RoomTestStore =
            RoomTestStore(TriliumDatabase.inMemory(ApplicationProvider.getApplicationContext()).also { open += it })

        fun closeAll() {
            open.forEach { it.close() }
            open.clear()
        }
    }
}
