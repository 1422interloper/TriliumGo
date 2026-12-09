package interloper.io.triliumgo.sync.testing

import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.engine.SyncEngine
import interloper.io.triliumgo.sync.engine.SyncResult
import interloper.io.triliumgo.sync.hash.EntityHashing
import interloper.io.triliumgo.sync.hash.TriliumHashes
import interloper.io.triliumgo.sync.net.SyncException
import interloper.io.triliumgo.sync.net.SyncHttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Runs a store and the sync engine against a real Trilium server. Subclasses (named *ServerTest)
 * supply the store. Skipped unless scripts/trilium-it.sh starts a server and passes its address
 * (Gradle properties triliumItUrl and triliumItPassword).
 */
abstract class TriliumServerContract {
    /** A new, empty store. */
    abstract fun newStore(): TestSyncStore

    private val url: String? = System.getProperty("trilium.it.url")
    private val password: String = System.getProperty("trilium.it.password") ?: "it-password"

    private lateinit var etapi: EtapiTestClient
    private lateinit var client: SyncHttpClient
    private lateinit var secret: String
    private var syncVersion = 0

    @Before
    fun connect() = runBlocking {
        assumeTrue("No Trilium test server; run scripts/trilium-it.sh", url != null)
        etapi = EtapiTestClient(url!!, password)
        client = SyncHttpClient(url.toHttpUrl())
        syncVersion = client.setupStatus().syncVersion
        secret = client.fetchSyncSeed(password).documentSecret
    }

    private fun engine(store: TestSyncStore) = SyncEngine(SyncHttpClient(url!!.toHttpUrl()), store, secret, syncVersion)

    @Test
    fun `server speaks a tested sync version`() {
        assertTrue("Server sync version $syncVersion", syncVersion in SyncConstants.TESTED_SYNC_VERSIONS)
    }

    @Test
    fun `wrong password is rejected`() = runBlocking {
        try {
            client.fetchSyncSeed("not-the-password")
            fail("expected SyncException")
        } catch (e: SyncException) {
            assertEquals(SyncException.Reason.WRONG_PASSWORD, e.reason)
        }
    }

    @Test
    fun `every fingerprint the server made matches ours, and integrity check passes`() = runBlocking {
        seedVariedContent()
        val store = newStore()

        val result = engine(store).sync()
        assertEquals(SyncResult.Outcome.SUCCESS, result.outcome)

        // Syncing again straight away has nothing to send.
        val again = engine(store).sync()
        assertEquals(SyncResult.Outcome.SUCCESS, again.outcome)
        assertEquals(0, again.pushed)

        val mismatches = mutableListOf<String>()
        val checkedPerEntity = sortedMapOf<String, Int>()
        for (entityName in EntityHashing.supportedEntities + "blobs") {
            for ((change, row) in store.recordsOf(entityName)) {
                if (change.isErased || row == null) continue
                val ours = if (entityName == "blobs") ReferenceSyncStore.blobHash(row) else EntityHashing.hash(entityName, row)
                checkedPerEntity.merge(entityName, 1, Int::plus)
                if (ours != change.hash && change.hash != freshAttachmentHash(entityName, row)) mismatches += "$entityName ${change.entityId}: server ${change.hash}, ours $ours, row $row"
            }
        }
        assertTrue("Fingerprint mismatches (${mismatches.size}):\n" + mismatches.take(10).joinToString("\n"), mismatches.isEmpty())
        for (entity in listOf("notes", "branches", "attributes", "revisions", "attachments", "blobs", "options", "etapi_tokens")) {
            assertTrue("No $entity checked: $checkedPerEntity", (checkedPerEntity[entity] ?: 0) > 0)
        }
        println("Fingerprints verified per entity: $checkedPerEntity")
    }

    @Test
    fun `blobIds are the hash of their content, binary included`() = runBlocking {
        seedVariedContent()
        val store = newStore()
        engine(store).sync()

        val wrong = store.recordsOf("blobs").filter { (change, row) ->
            row != null && !change.isErased && TriliumHashes.blobId(ReferenceSyncStore.blobBytes(row)) != change.entityId
        }
        assertTrue("blobIds not matching content: ${wrong.map { it.first.entityId }}", wrong.isEmpty())
    }

    @Test
    fun `a note created on the phone is pushed and reads back through ETAPI`() = runBlocking {
        val store = newStore()
        val engine = engine(store)
        engine.sync()

        val noteId = EntityIds.newEntityId()
        val title = "Pushed from Trilium Go ✓ ${noteId.take(4)}"
        val html = "<p>Hello from the phone 📱</p>"
        createLocalNote(store, noteId, title, html, parentNoteId = "root")

        val result = engine.sync()

        assertEquals(SyncResult.Outcome.SUCCESS, result.outcome)
        assertEquals(3, result.pushed) // blob, note, branch
        assertEquals(title, etapi.getNote(noteId)["title"]!!.jsonPrimitive.content)
        assertEquals(html, etapi.getContent(noteId))
    }

    @Test
    fun `a server edit reaches the phone, and a competing offline edit is parked`() = runBlocking {
        val store = newStore()
        val engine = engine(store)
        val noteId = etapi.noteId(etapi.createNote("root", "Shared note", "text", "<p>v1</p>"))
        engine.sync()

        // Edited on the server only: arrives normally.
        etapi.patchNote(noteId, "Edited on desktop")
        engine.sync()
        assertEquals("Edited on desktop", store.row("notes", noteId)!!["title"]!!.jsonPrimitive.content)

        // Now edited on both sides before syncing: the phone's edit must not silently win or lose.
        etapi.patchNote(noteId, "Desktop again")
        val phoneRow = JsonObject(store.row("notes", noteId)!! + ("title" to kotlinx.serialization.json.JsonPrimitive("Phone offline edit")))
        store.saveLocal("notes", phoneRow)

        val result = engine.sync()

        assertEquals(SyncResult.Outcome.CONFLICTS_PENDING, result.outcome)
        assertEquals(1, result.parkedConflicts)
        assertEquals("Desktop again", etapi.getNote(noteId)["title"]!!.jsonPrimitive.content) // not overwritten
        assertEquals("Phone offline edit", store.row("notes", noteId)!!["title"]!!.jsonPrimitive.content)

        // The user picks the desktop version; everything converges.
        store.resolveKeepRemote("notes", noteId)
        val after = engine.sync()
        assertEquals(SyncResult.Outcome.SUCCESS, after.outcome)
        assertEquals("Desktop again", store.row("notes", noteId)!!["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun `keeping the phone's version of a conflict overwrites the server`() = runBlocking {
        val store = newStore()
        val engine = engine(store)
        val noteId = etapi.noteId(etapi.createNote("root", "Contested", "text", "<p>v1</p>"))
        engine.sync()

        etapi.patchNote(noteId, "Desktop says")
        store.saveLocal("notes", JsonObject(store.row("notes", noteId)!! + ("title" to kotlinx.serialization.json.JsonPrimitive("Phone says"))))
        assertEquals(SyncResult.Outcome.CONFLICTS_PENDING, engine.sync().outcome)

        store.resolveKeepLocal("notes", noteId)
        val after = engine.sync()

        assertEquals(SyncResult.Outcome.SUCCESS, after.outcome)
        assertEquals("Phone says", etapi.getNote(noteId)["title"]!!.jsonPrimitive.content)
        assertEquals("Phone says", store.row("notes", noteId)!!["title"]!!.jsonPrimitive.content)
    }

    /**
     * Trilium hashes an attachment it has just created before utcDateScheduledForErasureSince is
     * assigned, so the field reads "undefined"; once reloaded from the database it reads "null".
     * Both are valid server hashes for the same row (docs/sync-protocol.md section 7).
     */
    private fun freshAttachmentHash(entityName: String, row: JsonObject): String? {
        if (entityName != "attachments" || row["utcDateScheduledForErasureSince"] !is JsonNull) return null
        val fields = listOf("attachmentId", "ownerId", "role", "mime", "title", "blobId").map { row[it]!!.jsonPrimitive.content } + "undefined"
        val deleted = row["isDeleted"]?.jsonPrimitive?.content.let { it != null && it != "0" && it != "false" && it != "null" }
        return TriliumHashes.entityHash(fields, deleted)
    }

    /** Content that exercises every hashed entity type and the awkward values. */
    private fun seedVariedContent() {
        val tag = EntityIds.random(4)
        val parent = etapi.noteId(etapi.createNote("root", "IT parent $tag", "text", "<p>parent</p>"))
        val text = etapi.noteId(etapi.createNote(parent, "Café ünïcode ✓ 😀 $tag", "text", "<p>Emoji 😀 and ü</p>"))
        etapi.addAttribute(text, "label", "todo", "")
        etapi.addAttribute(parent, "label", "project", "go", isInheritable = true)
        etapi.addAttribute(text, "relation", "relatesTo", parent)
        etapi.addBranch(text, "root", prefix = "Ref")
        etapi.createNote(parent, "Script $tag", "code", "console.log('hi');", mime = "application/javascript")
        val file = etapi.noteId(etapi.createNote(parent, "Binary $tag", "file", "", mime = "application/octet-stream"))
        etapi.putBinaryContent(file, ByteArray(256) { it.toByte() } + byteArrayOf(0xC3.toByte(), 0x28, 0xE2.toByte(), 0x82.toByte(), 0xF0.toByte()))
        etapi.addAttachment(text, "notes.txt", "attached text")
        etapi.createRevision(text)
        val doomed = etapi.noteId(etapi.createNote(parent, "To delete $tag", "text", "<p>bye</p>"))
        etapi.deleteNote(doomed)
    }

    private suspend fun createLocalNote(store: TestSyncStore, noteId: String, title: String, html: String, parentNoteId: String) {
        val now = SyncAuth.utcTimestamp()
        val local = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSZ"))
        val bytes = html.toByteArray()
        val blobId = TriliumHashes.blobId(bytes)
        store.saveLocal("blobs", buildJsonObject {
            put("blobId", blobId); put("content", Base64.getEncoder().encodeToString(bytes)); put("textRepresentation", JsonNull)
            put("dateModified", local); put("utcDateModified", now)
        })
        store.saveLocal("notes", buildJsonObject {
            put("noteId", noteId); put("title", title); put("isProtected", 0); put("type", "text"); put("mime", "text/html")
            put("blobId", blobId); put("isDeleted", 0); put("deleteId", JsonNull)
            put("dateCreated", local); put("dateModified", local); put("utcDateCreated", now); put("utcDateModified", now)
        })
        store.saveLocal("branches", buildJsonObject {
            put("branchId", "${parentNoteId}_$noteId"); put("noteId", noteId); put("parentNoteId", parentNoteId)
            put("notePosition", 1_000_000); put("prefix", JsonNull); put("isExpanded", 0); put("isDeleted", 0)
            put("deleteId", JsonNull); put("utcDateModified", now)
        })
    }
}
