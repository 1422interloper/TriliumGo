package interloper.io.triliumgo.sync.engine

import interloper.io.triliumgo.sync.net.SyncHttpClient
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import interloper.io.triliumgo.sync.protocol.SyncJson
import interloper.io.triliumgo.sync.protocol.UpdateRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Collections

class SyncEngineTest {
    private lateinit var server: MockWebServer
    private lateinit var fakeServer: FakeTriliumServer
    private lateinit var store: InMemoryStore

    @Before
    fun setUp() {
        fakeServer = FakeTriliumServer()
        server = MockWebServer()
        server.dispatcher = fakeServer
        server.start()
        store = InMemoryStore()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun engine() = SyncEngine(SyncHttpClient(server.url("/")), store, documentSecret = "secret", syncVersion = 41)

    @Test
    fun `one round pulls, pushes, pulls again, finishes and checks`() = runTest {
        store.addLocal(record("mine1", instanceId = "myInstance12"))
        fakeServer.maxEntityChangeId = 11
        fakeServer.pages += """{"entityChanges":[${recordJson("srv1", 11)}],"lastEntityChangeId":11,"outstandingPullCount":0}"""

        val result = engine().sync()

        assertEquals(SyncResult.Outcome.SUCCESS, result.outcome)
        assertEquals(1, result.rounds)
        assertEquals(1, result.pushed)
        assertEquals(1, result.pulled.applied)
        assertEquals(
            listOf("POST /api/login/sync", "GET /api/sync/changed", "PUT /api/sync/update", "GET /api/sync/changed", "POST /api/sync/finished", "GET /api/sync/check"),
            fakeServer.calls,
        )
        assertEquals(listOf("mine1"), fakeServer.pushed.map { it.entityChange.entityId })
        assertEquals(11L, store.lastPull)
        assertEquals(1L, store.lastPush)
    }

    @Test
    fun `changes that came from the server are not pushed back but the cursor moves past them`() = runTest {
        store.addLocal(record("fromServer", instanceId = FakeTriliumServer.SERVER_INSTANCE))
        store.addLocal(record("mine", instanceId = "myInstance12"))

        engine().sync()

        assertEquals(listOf("mine"), fakeServer.pushed.map { it.entityChange.entityId })
        assertEquals(2L, store.lastPush)
    }

    @Test
    fun `an empty page that moves the cursor is saved and pulling continues`() = runTest {
        fakeServer.pages += """{"entityChanges":[],"lastEntityChangeId":40,"outstandingPullCount":2}"""
        fakeServer.pages += """{"entityChanges":[${recordJson("srv41", 41)},${recordJson("srv42", 42)}],"lastEntityChangeId":42,"outstandingPullCount":0}"""
        fakeServer.maxEntityChangeId = 42

        val result = engine().sync()

        assertEquals(42L, store.lastPull)
        assertEquals(2, result.pulled.applied)
    }

    @Test
    fun `a diverged sector is re-queued on both sides and checked again`() = runTest {
        store.sectors = mapOf("notes" to mapOf("a" to "local"))
        fakeServer.hashesByCheck += mapOf("notes" to mapOf("a" to "remote"))
        fakeServer.hashesByCheck += mapOf("notes" to mapOf("a" to "local")) // fixed after re-sync

        val result = engine().sync()

        assertEquals(SyncResult.Outcome.SUCCESS, result.outcome)
        assertEquals(2, result.rounds)
        assertEquals(listOf("notes" to "a"), store.requeued)
        assertEquals(1, fakeServer.calls.count { it == "POST /api/sync/check-entity-changes" })
        assertEquals(1, fakeServer.calls.count { it == "POST /api/sync/queue-sector/notes/a" })
    }

    @Test
    fun `a sector that never converges is reported after three attempts`() = runTest {
        store.sectors = mapOf("blobs" to mapOf("z" to "local"))
        repeat(5) { fakeServer.hashesByCheck += mapOf("blobs" to mapOf("z" to "remote")) }

        val result = engine().sync()

        assertEquals(SyncResult.Outcome.DIVERGED, result.outcome)
        assertEquals(listOf("blobs" to "z"), result.unresolvedSectors)
        assertEquals(3, result.rounds)
        assertEquals(2, store.requeued.size)
    }

    private fun record(id: String, instanceId: String) = EntityChangeRecord(
        EntityChange(entityName = "notes", entityId = id, hash = "h$id", changeId = "c$id", instanceId = instanceId, utcDateChanged = "2026-12-10 00:00:00.000Z"),
        buildJsonObject { put("noteId", id); put("title", "Note $id") },
    )

    private fun recordJson(id: String, ecId: Long) =
        """{"entityChange":{"id":$ecId,"entityName":"notes","entityId":"$id","hash":"h","isErased":0,"isSynced":1,"changeId":"c$id","instanceId":"${FakeTriliumServer.SERVER_INSTANCE}"},"entity":{"noteId":"$id","title":"Server note"}}"""
}

/** Answers sync requests like a Trilium server would, and records what it was sent. */
private class FakeTriliumServer : Dispatcher() {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val pushed = Collections.synchronizedList(mutableListOf<EntityChangeRecord>())
    val pages = ArrayDeque<String>()
    val hashesByCheck = ArrayDeque<Map<String, Map<String, String>>>()
    var maxEntityChangeId = 0L
    private var lastHashes: Map<String, Map<String, String>> = emptyMap()

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        calls += "${request.method} $path"
        return when {
            path == "/api/login/sync" -> ok("""{"instanceId":"$SERVER_INSTANCE","maxEntityChangeId":$maxEntityChangeId}""")
            path == "/api/sync/update" -> {
                pushed += SyncJson.decodeFromString(UpdateRequest.serializer(), request.body!!.utf8()).entities
                ok("")
            }
            path == "/api/sync/changed" -> {
                val cursor = request.url.queryParameter("lastEntityChangeId")!!
                ok(pages.removeFirstOrNull() ?: """{"entityChanges":[],"lastEntityChangeId":$cursor,"outstandingPullCount":0}""")
            }
            path == "/api/sync/check" -> {
                lastHashes = hashesByCheck.removeFirstOrNull() ?: lastHashes
                ok(SyncJson.encodeToString(CheckBody.serializer(), CheckBody(lastHashes, maxEntityChangeId)))
            }
            else -> ok("")
        }
    }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()

    @kotlinx.serialization.Serializable
    private data class CheckBody(val entityHashes: Map<String, Map<String, String>>, val maxEntityChangeId: Long)

    companion object {
        const val SERVER_INSTANCE = "srvInstance1"
    }
}

/** The simplest SyncStore that behaves correctly, for engine tests. */
private class InMemoryStore : SyncStore {
    private val local = mutableListOf<OutgoingChange>()
    val applied = mutableListOf<EntityChangeRecord>()
    val requeued = mutableListOf<Pair<String, String>>()
    var lastPull = 0L
    var lastPush = 0L
    var sectors: Map<String, Map<String, String>> = emptyMap()

    fun addLocal(record: EntityChangeRecord) {
        local += OutgoingChange(local.size + 1L, record)
    }

    override suspend fun instanceId() = "myInstance12"
    override suspend fun lastSyncedPull() = lastPull
    override suspend fun setLastSyncedPull(id: Long) { lastPull = id }
    override suspend fun lastSyncedPush() = lastPush
    override suspend fun setLastSyncedPush(id: Long) { lastPush = id }
    override suspend fun outgoingChanges(afterId: Long, limit: Int) = local.filter { it.localId > afterId }.take(limit)
    override suspend fun hasOutgoingChangesAfter(afterId: Long) = local.any { it.localId > afterId }
    override suspend fun parkedConflictCount() = 0

    override suspend fun applyIncoming(records: List<EntityChangeRecord>, senderInstanceId: String, newPullCursor: Long): ApplyResult {
        applied += records
        lastPull = newPullCursor
        return ApplyResult(applied = records.size)
    }

    override suspend fun sectorHashes() = sectors
    override suspend fun requeueSector(entityName: String, sector: String) { requeued += entityName to sector }
}
