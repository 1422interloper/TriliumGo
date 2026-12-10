package interloper.io.triliumgo.data.edit

import interloper.io.triliumgo.data.RoomTestStore
import interloper.io.triliumgo.data.edit.NoteWriter.SaveResult
import interloper.io.triliumgo.data.sync.RowMapping
import interloper.io.triliumgo.sync.engine.SyncEngine
import interloper.io.triliumgo.sync.engine.SyncResult.Outcome
import interloper.io.triliumgo.sync.net.SyncHttpClient
import interloper.io.triliumgo.sync.testing.EtapiTestClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Edits made with [NoteWriter] against a real Trilium server: the server must store the rows, its
 * fingerprints must still match ours afterwards, and clashes must keep both versions.
 * Skipped unless scripts/trilium-it.sh passes a server address.
 */
@RunWith(RobolectricTestRunner::class)
class NoteWriterServerTest {
    private val url: String? = System.getProperty("trilium.it.url")
    private val password: String = System.getProperty("trilium.it.password") ?: "it-password"
    private lateinit var etapi: EtapiTestClient
    private lateinit var secret: String
    private var syncVersion = 0

    @Before
    fun connect() = runBlocking {
        assumeTrue("No Trilium test server; run scripts/trilium-it.sh", url != null)
        etapi = EtapiTestClient(url!!, password)
        val client = SyncHttpClient(url.toHttpUrl())
        syncVersion = client.setupStatus().syncVersion
        secret = client.fetchSyncSeed(password).documentSecret
    }

    @After
    fun close() = RoomTestStore.closeAll()

    private suspend fun sync(phone: RoomTestStore) = SyncEngine(SyncHttpClient(url!!.toHttpUrl()), phone, secret, syncVersion).sync()

    private fun writer(phone: RoomTestStore) = NoteWriter(phone.db, phone.store)

    @Test
    fun `a note made on the phone arrives intact`() = runBlocking {
        val phone = RoomTestStore.inMemory()
        assertEquals(Outcome.SUCCESS, sync(phone).outcome)

        val noteId = writer(phone).createNote("root", "Made on the phone ✓", "code", "text/x-kotlin", "fun main() = println(\"hi\")")
        val result = sync(phone)

        assertEquals(Outcome.SUCCESS, result.outcome) // includes the integrity check
        val note = etapi.getNote(noteId)
        assertEquals("Made on the phone ✓", note["title"]!!.jsonPrimitive.content)
        assertEquals("text/x-kotlin", note["mime"]!!.jsonPrimitive.content)
        assertTrue(note["parentNoteIds"]!!.jsonArray.any { it.jsonPrimitive.content == "root" })
        assertEquals("fun main() = println(\"hi\")", etapi.getContent(noteId))
    }

    @Test
    fun `phone edits replace the server's, and fingerprints match after edits on either side`() = runBlocking {
        val noteId = etapi.noteId(etapi.createNote("root", "Shared", "text", "<p>from the server</p>"))
        val phone = RoomTestStore.inMemory()
        sync(phone)
        val writer = writer(phone)

        var blob = phone.db.noteDao().note(noteId).first()!!.blobId
        blob = (writer.updateContent(noteId, "<p>draft</p>", blob) as SaveResult.Saved).blobId
        writer.updateContent(noteId, "<p>Edited on the <strong>phone</strong></p>", blob)
        writer.rename(noteId, "Shared, renamed")
        assertEquals(Outcome.SUCCESS, sync(phone).outcome)
        assertEquals("<p>Edited on the <strong>phone</strong></p>", etapi.getContent(noteId))
        assertEquals("Shared, renamed", etapi.getNote(noteId)["title"]!!.jsonPrimitive.content)

        // Now the server replaces it: the phone's old blob becomes unused on both sides.
        etapi.putContent(noteId, "<p>back on the server</p>")
        val after = sync(phone)
        assertEquals(Outcome.SUCCESS, after.outcome)
        assertEquals(0, after.pushed)
        val current = phone.db.noteDao().note(noteId).first()!!.blobId!!
        assertEquals("<p>back on the server</p>", phone.db.noteDao().blobContent(current).first()!!.decodeToString())
    }

    @Test
    fun `a clash keeps the phone's version and the server's as a revision`() = runBlocking {
        val noteId = etapi.noteId(etapi.createNote("root", "Clash", "text", "<p>original</p>"))
        val phone = RoomTestStore.inMemory()
        sync(phone)
        val blob = phone.db.noteDao().note(noteId).first()!!.blobId
        writer(phone).updateContent(noteId, "<p>phone version</p>", blob)
        etapi.putContent(noteId, "<p>desktop version</p>") // newer, while the phone's edit is unsent

        assertEquals(Outcome.CONFLICTS_PENDING, sync(phone).outcome)
        val conflict = phone.store.parkedConflicts().single()
        writer(phone).resolve(conflict, keepLocal = true, keepOtherAsRevision = true)

        assertEquals(Outcome.SUCCESS, sync(phone).outcome)
        assertEquals("<p>phone version</p>", etapi.getContent(noteId))

        // Another device sees the server's version kept as a revision.
        val other = RoomTestStore.inMemory()
        assertEquals(Outcome.SUCCESS, sync(other).outcome)
        val revisions = other.db.syncDao().rowsContaining("revisions", "\"noteId\":\"$noteId\"").map(RowMapping::parse)
        val kept = revisions.map { it["blobId"]!!.jsonPrimitive.content }
            .map { other.db.noteDao().blobContent(it).first()?.decodeToString() }
        assertTrue("revisions: $kept", "<p>desktop version</p>" in kept)
    }
}
