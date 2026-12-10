package interloper.io.triliumgo.sync.testing

import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The behaviour every SyncStore must have (docs/sync-protocol.md sections 5 and 9), without a
 * server. Subclasses supply the store.
 */
abstract class SyncStoreContract {
    /** A new, empty store. */
    abstract fun newStore(): TestSyncStore

    private val server = "srvInstance1"
    private val earlier = "2020-01-01 00:00:00.000Z"
    private val later = "2020-01-02 00:00:00.000Z"

    @Test
    fun `instanceId is created once and kept`() = runTest {
        val store = newStore()
        val id = store.instanceId()
        assertEquals(12, id.length)
        assertEquals(id, store.instanceId())
    }

    @Test
    fun `pulled rows are stored with the cursor and stamped with the sender`() = runTest {
        val store = newStore()
        val result = store.applyIncoming(listOf(remote(note("n1", "From desktop"))), server, 7)

        assertEquals(1, result.applied)
        assertEquals(7L, store.lastSyncedPull())
        assertEquals(note("n1", "From desktop"), store.row("notes", "n1"))
        assertEquals(server, store.recordsOf("notes").single().first.instanceId)
        // Stored like any change; the engine is what skips sending the server's own changes back.
        assertEquals(server, store.outgoingChanges(0, 10).single().record.entityChange.instanceId)
    }

    @Test
    fun `a change already known by changeId is skipped`() = runTest {
        val store = newStore()
        val record = remote(note("n1", "Once"))
        store.applyIncoming(listOf(record), server, 1)

        val again = store.applyIncoming(listOf(record), server, 2)

        assertEquals(1, again.skippedAlreadyKnown)
        assertEquals(0, again.applied)
        assertEquals(2L, store.lastSyncedPull())
    }

    @Test
    fun `a newer remote edit replaces an older local edit that was already sent`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("n1", "Mine"), earlier)
        markAllSent(store)

        val result = store.applyIncoming(listOf(remote(note("n1", "Theirs"), date = later)), server, 1)

        assertEquals(1, result.applied)
        assertEquals("Theirs", title(store, "n1"))
        assertEquals(0, store.parkedConflictCount())
    }

    @Test
    fun `an older remote edit loses to a newer local edit, which is sent again`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("n1", "Mine"), later)
        val sent = markAllSent(store)
        val originalChangeId = store.recordsOf("notes").single().first.changeId

        val result = store.applyIncoming(listOf(remote(note("n1", "Theirs"), date = earlier)), server, 1)

        assertEquals(1, result.keptLocal)
        assertEquals("Mine", title(store, "n1"))
        val resent = store.outgoingChanges(sent, 10).single().record.entityChange
        assertEquals(store.instanceId(), resent.instanceId)
        assertNotEquals(originalChangeId, resent.changeId)
    }

    @Test
    fun `a remote edit of an entity with an unsent local edit is parked`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("n1", "Mine"))

        val result = store.applyIncoming(listOf(remote(note("n1", "Theirs"), date = later)), server, 5)

        assertEquals(1, result.conflicts)
        assertEquals(1, store.parkedConflictCount())
        assertEquals("Mine", title(store, "n1"))
        assertEquals(5L, store.lastSyncedPull())
        assertTrue("A parked entity is not sent", store.outgoingChanges(0, 10).isEmpty())
        assertFalse(store.hasOutgoingChangesAfter(0))
    }

    @Test
    fun `the same content on both sides is not a conflict`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("n1", "Same"), earlier)

        val result = store.applyIncoming(listOf(remote(note("n1", "Same"), date = later)), server, 1)

        assertEquals(0, result.conflicts)
        assertEquals(0, store.parkedConflictCount())
    }

    @Test
    fun `keeping the remote version applies it and does not send it back`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("n1", "Mine"))
        store.applyIncoming(listOf(remote(note("n1", "Theirs"), date = later)), server, 1)

        store.resolveKeepRemote("notes", "n1")

        assertEquals(0, store.parkedConflictCount())
        assertEquals("Theirs", title(store, "n1"))
        assertEquals(server, store.outgoingChanges(0, 10).single().record.entityChange.instanceId)
    }

    @Test
    fun `keeping the local version sends it again with a newer date`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("n1", "Mine"), earlier)
        store.applyIncoming(listOf(remote(note("n1", "Theirs"), date = later)), server, 1)

        store.resolveKeepLocal("notes", "n1")

        assertEquals(0, store.parkedConflictCount())
        assertEquals("Mine", title(store, "n1"))
        val change = store.outgoingChanges(0, 10).single().record.entityChange
        assertEquals(store.instanceId(), change.instanceId)
        assertTrue("${change.utcDateChanged} should be after $later", change.utcDateChanged!! > later)
    }

    @Test
    fun `an erased change removes the row and is sent without an entity`() = runTest {
        val store = newStore()
        store.applyIncoming(listOf(remote(note("n1", "Doomed"))), server, 1)

        store.applyIncoming(listOf(remote("notes", "n1", entity = null, hash = "erasedHash", isErased = true)), server, 2)

        assertNull(store.row("notes", "n1"))
        assertTrue(store.recordsOf("notes").single().first.isErased)
        val outgoing = store.outgoingChanges(0, 10).single().record
        assertTrue(outgoing.entityChange.isErased)
        assertNull(outgoing.entity)
    }

    @Test
    fun `note_reordering moves branches`() = runTest {
        val store = newStore()
        store.applyIncoming(listOf(remote(branch("b1", "n1", "parent1", 10)), remote(branch("b2", "n2", "parent1", 20))), server, 1)

        val reorder = buildJsonObject { put("b1", 30); put("b2", 10) }
        store.applyIncoming(listOf(remote("note_reordering", "parent1", reorder, hash = "reorderHash")), server, 2)

        assertEquals(30, store.row("branches", "b1")!!["notePosition"]!!.jsonPrimitive.int)
        assertEquals(10, store.row("branches", "b2")!!["notePosition"]!!.jsonPrimitive.int)
    }

    @Test
    fun `device-local options are ignored`() = runTest {
        val store = newStore()
        store.applyIncoming(listOf(remote("options", "theme", entity = null, hash = "x")), server, 1)
        assertTrue(store.recordsOf("options").isEmpty())
    }

    @Test
    fun `a remote change dated in the future is stored as now`() = runTest {
        val store = newStore()
        store.applyIncoming(listOf(remote(note("n1", "Time traveller"), date = "2999-01-01 00:00:00.000Z")), server, 1)
        assertTrue(store.recordsOf("notes").single().first.utcDateChanged!! < "2999")
    }

    @Test
    fun `sectors are case sensitive`() = runTest {
        val store = newStore()
        store.saveLocal("notes", note("aNote0000001", "lower"))
        store.saveLocal("notes", note("ANote0000001", "upper"))
        val sent = markAllSent(store)

        val expected = TriliumHashes.sectorHashes(store.recordsOf("notes").map { (c, _) -> TriliumHashes.HashRow(c.entityName, c.entityId, c.hash, c.isErased) })
        assertEquals(expected, store.sectorHashes())
        assertEquals(setOf("a", "A"), store.sectorHashes().getValue("notes").keys)

        store.requeueSector("notes", "a")

        assertEquals(listOf("aNote0000001"), store.outgoingChanges(sent, 10).map { it.record.entityChange.entityId })
    }

    @Test
    fun `blob content round-trips as base64, null included`() = runTest {
        val store = newStore()
        val bytes = ByteArray(256) { it.toByte() }
        val blobId = TriliumHashes.blobId(bytes)
        val blob = blob(blobId, Base64.getEncoder().encodeToString(bytes))
        store.saveLocal("blobs", blob)

        assertEquals(blob, store.row("blobs", blobId))
        val change = store.outgoingChanges(0, 10).single().record
        assertEquals(blob, change.entity)
        assertEquals(TriliumHashes.blobHash(blobId, bytes, null), change.entityChange.hash)

        val empty = blob("emptyBlob123", null)
        store.applyIncoming(listOf(remote("blobs", "emptyBlob123", empty, hash = "h")), server, 1)
        assertEquals(JsonNull, store.row("blobs", "emptyBlob123")!!["content"])
    }

    @Test
    fun `blobs nothing refers to are purged before the fingerprints`() = runTest {
        val store = newStore()
        listOf("blobForNote1", "blobForAtt01", "blobOrphan01", "blobParked01").forEach { store.saveLocal("blobs", blob(it, null)) }
        store.saveLocal("notes", JsonObject(note("used", "Used") + ("blobId" to JsonPrimitive("blobForNote1"))))
        store.saveLocal("attachments", buildJsonObject { put("attachmentId", "att1"); put("ownerId", "used"); put("blobId", "blobForAtt01") })
        // An unsent local edit meets a server version pointing at another blob: parked, so that blob stays.
        store.saveLocal("notes", note("n1", "Mine"))
        store.applyIncoming(listOf(remote(JsonObject(note("n1", "Theirs") + ("blobId" to JsonPrimitive("blobParked01"))), later)), server, 1)
        assertEquals(1, store.parkedConflictCount())

        val blobSectors = store.sectorHashes().getValue("blobs")

        assertNull(store.row("blobs", "blobOrphan01"))
        assertTrue(store.recordsOf("blobs").none { it.first.entityId == "blobOrphan01" })
        listOf("blobForNote1", "blobForAtt01", "blobParked01").forEach { assertNotNull(it, store.row("blobs", it)) }
        val kept = store.recordsOf("blobs").map { (c, _) -> TriliumHashes.HashRow(c.entityName, c.entityId, c.hash, c.isErased) }
        assertEquals(TriliumHashes.sectorHashes(kept).getValue("blobs"), blobSectors)
    }

    @Test
    fun `outgoing changes come in order, after the cursor, up to the limit`() = runTest {
        val store = newStore()
        repeat(5) { store.saveLocal("notes", note("note$it", "Note $it")) }

        val first = store.outgoingChanges(0, 2)
        val rest = store.outgoingChanges(first.last().localId, 10)

        assertEquals(listOf("note0", "note1"), first.map { it.record.entityChange.entityId })
        assertEquals(listOf("note2", "note3", "note4"), rest.map { it.record.entityChange.entityId })
        assertEquals("Note 3", rest[1].record.entity!!["title"]!!.jsonPrimitive.content)
    }

    // ---- Helpers ----

    private suspend fun markAllSent(store: TestSyncStore): Long {
        val last = store.outgoingChanges(0, 1000).maxOf { it.localId }
        store.setLastSyncedPush(last)
        return last
    }

    private suspend fun title(store: TestSyncStore, noteId: String) = store.row("notes", noteId)!!["title"]!!.jsonPrimitive.content

    private fun remote(entity: JsonObject, date: String = earlier): EntityChangeRecord {
        val entityName = when {
            "noteId" in entity && "title" in entity -> "notes"
            "branchId" in entity -> "branches"
            else -> error("Unknown row $entity")
        }
        val id = entity[ReferenceSyncStore.primaryKey(entityName)]!!.jsonPrimitive.content
        return remote(entityName, id, entity, EntityHashing.hash(entityName, entity), date = date)
    }

    private fun remote(
        entityName: String,
        entityId: String,
        entity: JsonObject?,
        hash: String,
        isErased: Boolean = false,
        date: String = earlier,
    ) = EntityChangeRecord(
        EntityChange(
            entityName = entityName, entityId = entityId, hash = hash, isErased = isErased, utcDateChanged = date,
            isSynced = true, componentId = "NA", changeId = EntityIds.newChangeId(), instanceId = "desktop12345",
        ),
        entity,
    )

    protected fun note(noteId: String, title: String): JsonObject = buildJsonObject {
        put("noteId", noteId); put("title", title); put("isProtected", 0); put("type", "text"); put("mime", "text/html")
        put("blobId", "blob$noteId"); put("isDeleted", 0); put("deleteId", JsonNull)
        put("dateCreated", "2020-01-01 10:00:00.000+1000"); put("dateModified", "2020-01-01 10:00:00.000+1000")
        put("utcDateCreated", earlier); put("utcDateModified", earlier)
    }

    protected fun branch(branchId: String, noteId: String, parentNoteId: String, position: Int): JsonObject = buildJsonObject {
        put("branchId", branchId); put("noteId", noteId); put("parentNoteId", parentNoteId); put("notePosition", position)
        put("prefix", JsonNull); put("isExpanded", 0); put("isDeleted", 0); put("deleteId", JsonNull); put("utcDateModified", earlier)
    }

    private fun blob(blobId: String, content: String?): JsonObject = buildJsonObject {
        put("blobId", blobId); put("content", content?.let(::JsonPrimitive) ?: JsonNull); put("textRepresentation", JsonNull)
        put("dateModified", "2020-01-01 10:00:00.000+1000"); put("utcDateModified", earlier)
    }
}
