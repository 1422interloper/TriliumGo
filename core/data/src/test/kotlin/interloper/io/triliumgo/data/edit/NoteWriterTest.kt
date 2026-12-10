package interloper.io.triliumgo.data.edit

import androidx.test.core.app.ApplicationProvider
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.edit.NoteWriter.SaveResult
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class NoteWriterTest {
    private val now = Instant.parse("2026-12-10T09:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private lateinit var db: TriliumDatabase
    private lateinit var store: RoomSyncStore
    private lateinit var writer: NoteWriter

    @Before
    fun setUp() = runTest {
        db = TriliumDatabase.inMemory(ApplicationProvider.getApplicationContext())
        store = RoomSyncStore(db, clock)
        writer = NoteWriter(db, store, clock) { ZoneId.of("Europe/Berlin") }
        pull(
            note("root", "root", created = "2020-01-01 00:00:00.000Z"),
            note("old", "Old note", created = "2020-01-01 00:00:00.000Z", blobId = blob("<p>v1</p>")),
            branch("root", "old", 10), branch("root", "_hidden", 999_999_999),
        )
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `a new note goes after its siblings with Trilium's rows`() = runTest {
        val noteId = writer.createNote("root", "Groceries", "text", "text/html", "<p>milk</p>")

        val item = db.noteDao().children("root").first().last()
        assertEquals(noteId, item.noteId)
        assertEquals("root_$noteId", item.branchId)
        assertEquals(20, item.notePosition) // after "old" (10); _hidden's "always last" position is ignored
        val note = store.row("notes", noteId)!!
        assertEquals("2026-12-10 10:00:00.000+0100", note.text("dateCreated"))
        assertEquals("2026-12-10 09:00:00.000Z", note.text("utcDateModified"))
        assertEquals(TriliumHashes.blobId("<p>milk</p>".encodeToByteArray()), note.text("blobId"))
        // Exactly Trilium's columns, or the server skips the row.
        assertEquals(NOTE_COLUMNS, note.keys)
        assertEquals(BRANCH_COLUMNS, store.row("branches", "root_$noteId")!!.keys)
        // Pushed blob first, then note, then branch, each with our hash.
        val outgoing = store.outgoingChanges(pushedUpTo, 10).map { it.record.entityChange }
        assertEquals(listOf("blobs", "notes", "branches"), outgoing.map { it.entityName })
        assertEquals(EntityHashing.hash("notes", note), outgoing[1].hash)
    }

    @Test
    fun `newNotesOnTop puts a new note first`() = runTest {
        pull(label("root", "newNotesOnTop"))
        val noteId = writer.createNote("root", "Top", "text", "text/html", "")
        assertEquals(noteId, db.noteDao().children("root").first().first().noteId)
    }

    @Test
    fun `saving content makes a new blob, drops the old one and keeps a revision`() = runTest {
        val oldBlob = store.row("notes", "old")!!.text("blobId")!!

        val result = writer.updateContent("old", "<p>v2</p>", expectedBlobId = oldBlob) as SaveResult.Saved

        assertEquals(TriliumHashes.blobId("<p>v2</p>".encodeToByteArray()), result.blobId)
        assertEquals(result.blobId, store.row("notes", "old")!!.text("blobId"))
        // The note is older than the 10-minute snapshot interval and had no revision: one is kept, holding v1.
        val revision = rows("revisions").single()
        assertEquals(REVISION_COLUMNS, revision.keys)
        assertEquals(oldBlob, revision.text("blobId"))
        assertEquals("Old note", revision.text("title"))
        assertNotNull("the revision still needs the old blob", store.row("blobs", oldBlob))
    }

    @Test
    fun `a blob replaced before it was sent is never sent`() = runTest {
        pull(option("revisionSnapshotTimeInterval", "999999999")) // no revisions in the way
        val first = (writer.updateContent("old", "<p>draft</p>", store.row("notes", "old")!!.text("blobId")) as SaveResult.Saved).blobId
        writer.updateContent("old", "<p>final</p>", first)

        assertNull(store.row("blobs", first))
        val sentBlobs = store.outgoingChanges(pushedUpTo, 100).map { it.record.entityChange }.filter { it.entityName == "blobs" }
        assertEquals(listOf(TriliumHashes.blobId("<p>final</p>".encodeToByteArray())), sentBlobs.map { it.entityId })
    }

    @Test
    fun `one revision per snapshot interval`() = runTest {
        var blob = store.row("notes", "old")!!.text("blobId")
        repeat(3) { blob = (writer.updateContent("old", "<p>edit $it</p>", blob) as SaveResult.Saved).blobId }
        assertEquals(1, rows("revisions").size)
    }

    @Test
    fun `a note created moments ago gets no revision, and disableVersioning stops them`() = runTest {
        pull(note("fresh", "Fresh", created = "2026-12-10 08:58:00.000Z"), label("old", "disableVersioning"))
        writer.updateContent("fresh", "<p>x</p>", store.row("notes", "fresh")!!.text("blobId"))
        writer.updateContent("old", "<p>x</p>", store.row("notes", "old")!!.text("blobId"))
        assertTrue(rows("revisions").isEmpty())
    }

    @Test
    fun `a save over a version the editor never saw is refused`() = runTest {
        val result = writer.updateContent("old", "<p>mine</p>", expectedBlobId = "someOtherBlob")
        assertEquals(SaveResult.ChangedElsewhere(store.row("notes", "old")!!.text("blobId")), result)
        assertTrue(rows("revisions").isEmpty())
    }

    @Test
    fun `protected and deleted notes are not written`() = runTest {
        pull(note("secret", "c2VjcmV0", isProtected = 1), note("gone", "Gone", isDeleted = 1))
        assertEquals(SaveResult.NotWritable, writer.updateContent("secret", "x", "blobsecret"))
        assertEquals(SaveResult.NotWritable, writer.updateContent("gone", "x", "blobgone"))
        assertFalse(writer.rename("secret", "Plain"))
    }

    @Test
    fun `renaming updates the title and the tree`() = runTest {
        assertTrue(writer.rename("old", "New name"))
        assertEquals("New name", db.noteDao().children("root").first().single().title)
        assertEquals("notes", store.outgoingChanges(pushedUpTo, 10).single().record.entityChange.entityName)
    }

    @Test
    fun `keeping either side of a conflict can keep the other as a revision`() = runTest {
        val serverBlob = blob("<p>theirs</p>")
        writer.rename("old", "Mine")
        pull(note("old", "Theirs", created = "2020-01-01 00:00:00.000Z", blobId = serverBlob, date = "2026-12-10 09:30:00.000Z"))
        val conflict = store.parkedConflicts().single()

        writer.resolve(conflict, keepLocal = true, keepOtherAsRevision = true)

        assertEquals("Mine", store.row("notes", "old")!!.text("title"))
        val revision = rows("revisions").single()
        assertEquals("Theirs", revision.text("title"))
        assertEquals(serverBlob, revision.text("blobId"))
        assertEquals(0, store.parkedConflictCount())
    }

    // ---- Helpers ----

    private var pushedUpTo = 0L

    /** Applies rows as if pulled from the server, then marks everything so far as sent. */
    private suspend fun pull(vararg rows: Pair<String, JsonObject>) {
        store.applyIncoming(
            rows.map { (entityName, row) ->
                val key = mapOf("notes" to "noteId", "branches" to "branchId", "attributes" to "attributeId", "blobs" to "blobId", "options" to "name")
                val id = row.text(key.getValue(entityName))!!
                val hash = if (entityName == "blobs") "h" else EntityHashing.hash(entityName, row)
                val date = row.text("utcDateModified") ?: "2020-01-01 00:00:00.000Z"
                EntityChangeRecord(
                    EntityChange(entityName = entityName, entityId = id, hash = hash, utcDateChanged = date, componentId = "NA", changeId = EntityIds.newChangeId(), instanceId = "srvInstance1"),
                    row,
                )
            },
            "srvInstance1", 1,
        )
        pushedUpTo = store.outgoingChanges(0, 10_000).maxOfOrNull { it.localId } ?: 0
        store.setLastSyncedPush(pushedUpTo)
    }

    private suspend fun blob(html: String): String {
        val bytes = html.encodeToByteArray()
        val id = TriliumHashes.blobId(bytes)
        pull("blobs" to buildJsonObject {
            put("blobId", id); put("content", java.util.Base64.getEncoder().encodeToString(bytes)); put("textRepresentation", JsonNull)
            put("dateModified", "2020-01-01 00:00:00.000+0000"); put("utcDateModified", "2020-01-01 00:00:00.000Z")
        })
        return id
    }

    private suspend fun rows(entityName: String): List<JsonObject> =
        db.syncDao().rowsContaining(entityName, "{").map(interloper.io.triliumgo.data.sync.RowMapping::parse)

    private fun JsonObject.text(key: String) = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    private fun note(
        noteId: String, title: String, created: String = "2020-01-01 00:00:00.000Z", blobId: String = "blob$noteId",
        isProtected: Int = 0, isDeleted: Int = 0, date: String = created,
    ) = "notes" to buildJsonObject {
        put("noteId", noteId); put("title", title); put("isProtected", isProtected); put("type", "text"); put("mime", "text/html")
        put("blobId", blobId); put("isDeleted", isDeleted); put("deleteId", JsonNull)
        put("dateCreated", "2020-01-01 01:00:00.000+0100"); put("dateModified", "2020-01-01 01:00:00.000+0100")
        put("utcDateCreated", created); put("utcDateModified", date)
    }

    private fun branch(parent: String, noteId: String, position: Int) = "branches" to buildJsonObject {
        put("branchId", "${parent}_$noteId"); put("noteId", noteId); put("parentNoteId", parent); put("notePosition", position)
        put("prefix", JsonNull); put("isExpanded", 0); put("isDeleted", 0); put("deleteId", JsonNull)
        put("utcDateModified", "2020-01-01 00:00:00.000Z")
    }

    private fun label(noteId: String, name: String) = "attributes" to buildJsonObject {
        put("attributeId", "attr$name".take(12)); put("noteId", noteId); put("type", "label"); put("name", name); put("value", "")
        put("position", 10); put("isInheritable", 0); put("isDeleted", 0); put("deleteId", JsonNull)
        put("utcDateModified", "2020-01-01 00:00:00.000Z")
    }

    private fun option(name: String, value: String) = "options" to buildJsonObject {
        put("name", name); put("value", value); put("isSynced", 1); put("utcDateModified", "2020-01-01 00:00:00.000Z")
    }

    private companion object {
        val NOTE_COLUMNS = setOf(
            "noteId", "title", "isProtected", "type", "mime", "blobId", "isDeleted", "deleteId",
            "dateCreated", "dateModified", "utcDateCreated", "utcDateModified",
        )
        val BRANCH_COLUMNS = setOf(
            "branchId", "noteId", "parentNoteId", "notePosition", "prefix", "isExpanded", "isDeleted", "deleteId", "utcDateModified",
        )
        val REVISION_COLUMNS = setOf(
            "revisionId", "noteId", "type", "mime", "title", "description", "source", "isProtected", "blobId",
            "utcDateLastEdited", "utcDateCreated", "utcDateModified", "dateLastEdited", "dateCreated",
        )
    }
}
