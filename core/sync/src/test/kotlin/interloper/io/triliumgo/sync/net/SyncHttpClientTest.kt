package interloper.io.triliumgo.sync.net

import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import interloper.io.triliumgo.sync.protocol.SyncJson
import interloper.io.triliumgo.sync.protocol.UpdateRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class SyncHttpClientTest {
    private lateinit var server: MockWebServer
    private val clock = Clock.fixed(Instant.parse("2026-12-10T01:02:03.456Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun client(pageSize: Int = 1_000_000) = SyncHttpClient(server.url("/trilium/"), clock = clock, pageSize = pageSize)

    private fun json(body: String, code: Int = 200, vararg headers: Pair<String, String>) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json")
            .apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build()

    @Test
    fun `sync seed sends credentials and reads the secret`() = runTest {
        server.enqueue(json("""{"options":[{"name":"documentId","value":"doc1","isSynced":0},{"name":"documentSecret","value":"s3cret"}],"syncVersion":41}"""))

        val seed = client().fetchSyncSeed("hunter2", totpCode = "123456")

        assertEquals("doc1", seed.documentId)
        assertEquals("s3cret", seed.documentSecret)
        val request = server.takeRequest()
        assertEquals("/trilium/api/setup/sync-seed", request.url.encodedPath)
        assertEquals("dummy:hunter2", String(Base64.getDecoder().decode(request.headers["trilium-cred"]!!)))
        assertEquals("123456", request.headers["trilium-totp"])
    }

    @Test
    fun `wrong password is classified`() = runTest {
        server.enqueue(MockResponse.Builder().code(401).body("Incorrect password").build())
        try {
            client().fetchSyncSeed("nope")
            fail("expected SyncException")
        } catch (e: SyncException) {
            assertEquals(SyncException.Reason.WRONG_PASSWORD, e.reason)
        }
    }

    @Test
    fun `login posts the signed timestamp and later calls carry the session cookie`() = runTest {
        server.enqueue(json("""{"instanceId":"srvInstance1","maxEntityChangeId":77}""", 200, "Set-Cookie" to "trilium.sid=abc123; Path=/; HttpOnly"))
        server.enqueue(json("""{"entityHashes":{},"maxEntityChangeId":77}"""))
        val client = client()

        val login = client.login("aBcD1234secretXYZ", 41)
        client.check()

        assertEquals("srvInstance1", login.instanceId)
        assertEquals(77L, login.maxEntityChangeId)
        val body = SyncJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertEquals("2026-12-10 01:02:03.456Z", body["timestamp"]!!.jsonPrimitive.content)
        assertEquals(41, body["syncVersion"]!!.jsonPrimitive.int)
        assertEquals("i/irWWN1nZLW5/lexf8f9QhDhbr3Y61h4mtdW5o8ut8=", body["hash"]!!.jsonPrimitive.content)
        assertEquals("trilium.sid=abc123", server.takeRequest().headers["Cookie"])
    }

    @Test
    fun `sync version mismatch is classified`() = runTest {
        server.enqueue(json("""{"message":"Non-matching sync versions, local is version 42, remote is 41."}""", 400))
        try {
            client().login("secret", 41)
            fail("expected SyncException")
        } catch (e: SyncException) {
            assertEquals(SyncException.Reason.SYNC_VERSION_MISMATCH, e.reason)
            assertEquals(400, e.statusCode)
        }
    }

    @Test
    fun `changed sends the cursor and reads 0 and 1 as booleans`() = runTest {
        server.enqueue(
            json(
                """{"entityChanges":[{"entityChange":{"id":5,"entityName":"notes","entityId":"n1","hash":"h","isErased":0,"isSynced":1,
                "utcDateChanged":"2026-12-10 00:00:00.000Z","changeId":"c1","instanceId":"srv","componentId":"NA"},
                "entity":{"noteId":"n1","title":"T"}},
                {"entityChange":{"id":6,"entityName":"blobs","entityId":"b1","hash":"h2","isErased":true,"isSynced":true}}],
                "lastEntityChangeId":6,"outstandingPullCount":0}""",
            ),
        )

        val page = client().changed("myInstance12", 4, maxBlobContentSize = 5_000_000, logMarkerId = "mark")

        val url = server.takeRequest().url
        assertEquals("myInstance12", url.queryParameter("instanceId"))
        assertEquals("4", url.queryParameter("lastEntityChangeId"))
        assertEquals("5000000", url.queryParameter("maxBlobContentSize"))
        assertEquals(2, page.entityChanges.size)
        assertFalse(page.entityChanges[0].entityChange.isErased)
        assertTrue(page.entityChanges[1].entityChange.isErased)
        assertNull(page.entityChanges[1].entity)
        assertEquals(6L, page.lastEntityChangeId)
    }

    @Test
    fun `small update goes as one json page`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).build())

        client().update(listOf(record("n1")), "myInstance12")

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("1", request.headers["pageCount"])
        assertEquals("0", request.headers["pageIndex"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        val sent = SyncJson.decodeFromString(UpdateRequest.serializer(), request.body!!.utf8())
        assertEquals("myInstance12", sent.instanceId)
        assertEquals("n1", sent.entities.single().entityChange.entityId)
    }

    @Test
    fun `large update is split into text pages that join back into the same json`() = runTest {
        val records = (1..20).map { record("note$it") }
        val expected = SyncJson.encodeToString(UpdateRequest.serializer(), UpdateRequest(records, "myInstance12"))
        val pageCount = SyncHttpClient.splitIntoPages(expected, 300).size
        repeat(pageCount) { server.enqueue(MockResponse.Builder().code(200).build()) }

        client(pageSize = 300).update(records, "myInstance12")

        val requests = (0 until pageCount).map { server.takeRequest() }
        assertTrue(pageCount > 1)
        assertEquals(1, requests.map { it.headers["requestId"] }.toSet().size)
        requests.forEachIndexed { i, r ->
            assertEquals(pageCount.toString(), r.headers["pageCount"])
            assertEquals(i.toString(), r.headers["pageIndex"])
            assertTrue(r.headers["Content-Type"]!!.startsWith("text/plain"))
        }
        assertEquals(expected, requests.joinToString("") { it.body!!.utf8() })
    }

    @Test
    fun `pages never split a surrogate pair`() {
        val body = "ab😀cd" // emoji = high + low surrogate at index 2 and 3
        val pages = SyncHttpClient.splitIntoPages(body, 3)
        assertEquals(body, pages.joinToString(""))
        pages.forEach { page ->
            assertFalse(Character.isHighSurrogate(page.last()))
            assertFalse(Character.isLowSurrogate(page.first()))
        }
    }

    private fun record(id: String) = EntityChangeRecord(
        EntityChange(entityName = "notes", entityId = id, hash = "hash", changeId = "change$id", instanceId = "myInstance12"),
        buildJsonObject { put("noteId", id); put("title", "Note $id") },
    )
}
