package interloper.io.triliumgo.sync.hash

import interloper.io.triliumgo.sync.SyncConstants
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Expected values were computed independently with Node's crypto module, following
 * docs/sync-protocol.md, except EMPTY_BLOB_ID, which is Trilium's own published constant.
 * Real-server fixtures will replace the Node values once the integration test exists.
 */
class TriliumHashesTest {
    private val html = "<p>Hello Trilium</p>".toByteArray()

    @Test
    fun `blobId of empty content matches Trilium's EMPTY_BLOB_ID`() {
        assertEquals(SyncConstants.EMPTY_BLOB_ID, TriliumHashes.blobId(ByteArray(0)))
    }

    @Test
    fun `blobId of text content`() {
        assertEquals("1VdTDbkqaKv3Kw4oSDMU", TriliumHashes.blobId(html))
    }

    @Test
    fun `protected content gets a different blobId than the same plaintext`() {
        val protectedId = TriliumHashes.blobId("secret".toByteArray(), isProtected = true)
        assertEquals("f8NvXC3Zf7Mc19LZUnrq", protectedId)
        assertNotEquals(TriliumHashes.blobId("secret".toByteArray()), protectedId)
    }

    @Test
    fun `blobId never contains plus or slash`() {
        repeat(200) { i ->
            val id = TriliumHashes.blobId("content $i".toByteArray())
            assertEquals(20, id.length)
            assertFalse(id.contains('+') || id.contains('/'))
        }
    }

    @Test
    fun `blob hash with and without text representation`() {
        assertEquals("bnxlkdLHJrMXEXX7JAKXWbx8uOk=", TriliumHashes.blobHash("1VdTDbkqaKv3Kw4oSDMU", html, null))
        assertEquals("bnxlkdLHJrMXEXX7JAKXWbx8uOk=", TriliumHashes.blobHash("1VdTDbkqaKv3Kw4oSDMU", html, ""))
        assertEquals("/tD4IWjuxa1bUE8Xewdd7VG2vXw=", TriliumHashes.blobHash("BLOBID", "content".toByteArray(), "text rep"))
    }

    @Test
    fun `note hash writes isProtected as false and appends deleted`() {
        val row = buildJsonObject {
            put("noteId", "abcNote12345")
            put("title", "Shopping list")
            put("isProtected", 0)
            put("type", "text")
            put("mime", "text/html")
            put("blobId", "1VdTDbkqaKv3Kw4oSDMU")
            put("isDeleted", 0)
            put("notePosition", 10) // not hashed
        }
        assertEquals("tfUN92bNiS", EntityHashing.hash("notes", row))

        val deleted = buildJsonObject { row.forEach { (k, v) -> put(k, v) }; put("isDeleted", 1) }
        assertEquals("JPpPHkaCP2", EntityHashing.hash("notes", deleted))
    }

    @Test
    fun `branch hash writes a null prefix as null`() {
        val row = buildJsonObject {
            put("branchId", "br_abc")
            put("noteId", "abcNote12345")
            put("parentNoteId", "root")
            put("prefix", JsonNull)
            put("isDeleted", 0)
        }
        assertEquals("l+mQVHM8ox", EntityHashing.hash("branches", row))
    }

    @Test
    fun `attribute hash writes a null value as empty and isInheritable as true`() {
        val row = buildJsonObject {
            put("attributeId", "attr1")
            put("noteId", "abcNote12345")
            put("type", "label")
            put("name", "todo")
            put("value", JsonNull)
            put("isInheritable", 1)
        }
        assertEquals("Fkg85o/ZZ8", EntityHashing.hash("attributes", row))
    }

    @Test
    fun `hash text is NFC normalised`() {
        val decomposed = buildJsonObject { put("name", "o1"); put("value", "café") }
        val composed = buildJsonObject { put("name", "o1"); put("value", "café") }
        assertEquals("M8Ie+vjbUo", EntityHashing.hash("options", decomposed))
        assertEquals("M8Ie+vjbUo", EntityHashing.hash("options", composed))
    }

    @Test
    fun `truthiness follows JavaScript`() {
        assertFalse(EntityHashing.truthy(JsonPrimitive(0)))
        assertFalse(EntityHashing.truthy(JsonNull))
        assertFalse(EntityHashing.truthy(JsonPrimitive("")))
        assertTrue(EntityHashing.truthy(JsonPrimitive(1)))
        assertTrue(EntityHashing.truthy(JsonPrimitive(true)))
        assertTrue(EntityHashing.truthy(JsonPrimitive("0"))) // a non-empty string is truthy in JS
    }

    @Test
    fun `sector hash concatenates hash and erased flag in entityId order`() {
        val rows = listOf(
            TriliumHashes.HashRow("notes", "aY", "klmnopqrst", isErased = true),
            TriliumHashes.HashRow("notes", "aX", "abcdefghij", isErased = false),
            TriliumHashes.HashRow("note_reordering", "aZ", "ignored", isErased = false),
        )
        val sectors = TriliumHashes.sectorHashes(rows)
        assertEquals(mapOf("notes" to mapOf("a" to "7k9NLIElHjVqzt35xxwgriqndXI=")), sectors)
    }

    @Test
    fun `diverged sectors are found in both directions`() {
        val local = mapOf("notes" to mapOf("a" to "1", "b" to "2"))
        val remote = mapOf("notes" to mapOf("a" to "1", "c" to "3"), "blobs" to mapOf("z" to "9"))
        assertEquals(
            listOf("notes" to "b", "notes" to "c", "blobs" to "z"),
            TriliumHashes.divergedSectors(local, remote),
        )
    }
}
