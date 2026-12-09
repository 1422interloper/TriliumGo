package interloper.io.triliumgo.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the Room store adds beyond the shared contract: projections for the screens, persistence. */
@RunWith(RobolectricTestRunner::class)
class RoomStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = "srvInstance1"

    @After
    fun close() = RoomTestStore.closeAll()

    @Test
    fun `the tree shows live children in position order, with child counts`() = runTest {
        val test = RoomTestStore.inMemory()
        test.applyIncoming(
            listOf(
                remote("notes", note("parent", "Parent")),
                remote("notes", note("b", "Second")),
                remote("notes", note("a", "First")),
                remote("notes", note("gone", "Deleted", isDeleted = 1)),
                remote("notes", note("grandchild", "Grandchild")),
                remote("branches", branch("root_parent", "parent", "root", 10)),
                remote("branches", branch("parent_b", "b", "parent", 20)),
                remote("branches", branch("parent_a", "a", "parent", 10, prefix = "Ref")),
                remote("branches", branch("parent_gone", "gone", "parent", 30)),
                remote("branches", branch("a_grandchild", "grandchild", "a", 10)),
            ),
            server, 1,
        )

        val children = test.db.noteDao().children("parent").first()

        assertEquals(listOf("First", "Second"), children.map { it.title })
        assertEquals("Ref", children[0].prefix)
        assertEquals(listOf(1, 0), children.map { it.childCount })
    }

    @Test
    fun `erasing and reordering update the tree`() = runTest {
        val test = RoomTestStore.inMemory()
        test.applyIncoming(
            listOf(
                remote("notes", note("a", "A")), remote("notes", note("b", "B")),
                remote("branches", branch("p_a", "a", "p", 10)), remote("branches", branch("p_b", "b", "p", 20)),
            ),
            server, 1,
        )

        val reorder = buildJsonObject { put("p_a", 30) }
        test.applyIncoming(listOf(record("note_reordering", "p", reorder, "h")), server, 2)
        assertEquals(listOf("B", "A"), test.db.noteDao().children("p").first().map { it.title })

        test.applyIncoming(listOf(record("branches", "p_b", null, "h2", isErased = true)), server, 3)
        assertEquals(listOf("A"), test.db.noteDao().children("p").first().map { it.title })
    }

    @Test
    fun `attributes are queryable per note`() = runTest {
        val test = RoomTestStore.inMemory()
        val label = buildJsonObject {
            put("attributeId", "attr1"); put("noteId", "n1"); put("type", "label"); put("name", "todo"); put("value", "")
            put("position", 10); put("isInheritable", 0); put("isDeleted", 0); put("deleteId", JsonNull); put("utcDateModified", "2020-01-01 00:00:00.000Z")
        }
        test.saveLocal("attributes", label)

        val attributes = test.db.noteDao().attributes("n1").first()

        assertEquals("todo", attributes.single().name)
        assertEquals("label", attributes.single().type)
    }

    @Test
    fun `instanceId, cursors and rows survive reopening the database`() = runTest {
        val name = "reopen-${EntityIds.random(6)}.db"
        val first = TriliumDatabase.open(context, name)
        val store = RoomSyncStore(first)
        val instanceId = store.instanceId()
        store.applyIncoming(listOf(remote("notes", note("n1", "Kept"))), server, 42)
        store.setLastSyncedPush(7)
        first.close()

        val second = TriliumDatabase.open(context, name)
        val reopened = RoomSyncStore(second)

        assertEquals(instanceId, reopened.instanceId())
        assertEquals(42L, reopened.lastSyncedPull())
        assertEquals(7L, reopened.lastSyncedPush())
        assertEquals("Kept", reopened.row("notes", "n1")!!["title"].toString().trim('"'))
        second.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `a failed page leaves nothing behind`() = runTest {
        val test = RoomTestStore.inMemory()
        val broken = record("blobs", "badBlob00001", buildJsonObject { put("blobId", "badBlob00001"); put("content", "not base64 !!") }, "h")

        runCatching { test.applyIncoming(listOf(remote("notes", note("n1", "Half")), broken), server, 9) }

        assertNull(test.row("notes", "n1"))
        assertEquals(0L, test.lastSyncedPull())
    }

    private fun remote(entityName: String, row: JsonObject) = record(entityName, row.values.first().toString().trim('"'), row, EntityHashing.hash(entityName, row))

    private fun record(entityName: String, entityId: String, entity: JsonObject?, hash: String, isErased: Boolean = false) = EntityChangeRecord(
        EntityChange(
            entityName = entityName, entityId = entityId, hash = hash, isErased = isErased, utcDateChanged = "2020-01-01 00:00:00.000Z",
            componentId = "NA", changeId = EntityIds.newChangeId(), instanceId = "desktop12345",
        ),
        entity,
    )

    private fun note(noteId: String, title: String, isDeleted: Int = 0) = buildJsonObject {
        put("noteId", noteId); put("title", title); put("isProtected", 0); put("type", "text"); put("mime", "text/html")
        put("blobId", JsonNull); put("isDeleted", isDeleted); put("deleteId", JsonNull)
        put("dateCreated", "2020-01-01 10:00:00.000+1000"); put("dateModified", "2020-01-01 10:00:00.000+1000")
        put("utcDateCreated", "2020-01-01 00:00:00.000Z"); put("utcDateModified", "2020-01-01 00:00:00.000Z")
    }

    private fun branch(branchId: String, noteId: String, parentNoteId: String, position: Int, prefix: String? = null) = buildJsonObject {
        put("branchId", branchId); put("noteId", noteId); put("parentNoteId", parentNoteId); put("notePosition", position)
        put("prefix", prefix); put("isExpanded", 0); put("isDeleted", 0); put("deleteId", JsonNull); put("utcDateModified", "2020-01-01 00:00:00.000Z")
    }
}
