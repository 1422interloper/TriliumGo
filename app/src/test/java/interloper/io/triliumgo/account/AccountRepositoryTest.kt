package interloper.io.triliumgo.account

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import interloper.io.triliumgo.FakeSecretStore
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.net.SyncException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AccountRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var db: TriliumDatabase
    private val secrets = FakeSecretStore()
    private lateinit var repo: DefaultAccountRepository

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        db = TriliumDatabase.inMemory(ApplicationProvider.getApplicationContext())
        val dataStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
            File(folder.root, "settings.preferences_pb")
        }
        repo = DefaultAccountRepository(dataStore, secrets, db, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    private val url get() = server.url("/").toString()

    private fun status(initialized: Boolean = true, version: Int = 41) =
        json("""{"isInitialized":$initialized,"schemaExists":$initialized,"syncVersion":$version}""")

    private fun seed(documentId: String) =
        json("""{"options":[{"name":"documentId","value":"$documentId"},{"name":"documentSecret","value":"secret-$documentId"}],"syncVersion":41}""")

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    @Test
    fun `probe reports compatible, untested and not-set-up servers`() = runTest {
        server.enqueue(status())
        server.enqueue(status(version = 99))
        server.enqueue(status(initialized = false))
        assertEquals(ServerProbe.Compatible(41), repo.probe(url))
        assertEquals(ServerProbe.Untested(99), repo.probe(url))
        assertEquals(ServerProbe.NotSetUp, repo.probe(url))
        assertEquals(ServerProbe.InvalidUrl, repo.probe("ftp://nope"))
    }

    @Test
    fun `something that is not Trilium is unreachable, not a crash`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("<html>router login</html>").build())
        assertTrue(repo.probe(url) is ServerProbe.Unreachable)
    }

    @Test
    fun `connecting keeps the secret, not the password`() = runTest {
        server.enqueue(status())
        server.enqueue(seed("doc1"))

        val result = repo.connect(url, "hunter2", null)

        assertEquals(ConnectResult.Connected(Account(url, "doc1", 41)), result)
        assertEquals(Account(url, "doc1", 41), repo.account.first())
        assertEquals("secret-doc1", repo.documentSecret())
        assertTrue(secrets.values.values.none { it.contains("hunter2") })
    }

    @Test
    fun `a wrong password is reported and nothing is saved`() = runTest {
        server.enqueue(status())
        server.enqueue(MockResponse.Builder().code(401).body("Incorrect password").build())

        val result = repo.connect(url, "nope", null) as ConnectResult.Failed

        assertEquals(SyncException.Reason.WRONG_PASSWORD, result.reason)
        assertNull(repo.account.first())
        assertNull(repo.documentSecret())
    }

    @Test
    fun `switching to another document empties the database, reconnecting to the same one does not`() = runTest {
        server.enqueue(status()); server.enqueue(seed("doc1"))
        repo.connect(url, "pw", null)
        RoomSyncStore(db).saveLocal("options", buildJsonObject { put("name", "o1"); put("value", "v") })

        server.enqueue(status()); server.enqueue(seed("doc1"))
        repo.connect(url, "pw", null)
        assertNotNull(RoomSyncStore(db).row("options", "o1"))

        server.enqueue(status()); server.enqueue(seed("doc2"))
        repo.connect(url, "pw", null)
        assertNull(RoomSyncStore(db).row("options", "o1"))
        assertEquals("doc2", repo.account.first()!!.documentId)
    }

    @Test
    fun `disconnect forgets everything`() = runTest {
        server.enqueue(status()); server.enqueue(seed("doc1"))
        repo.connect(url, "pw", null)
        RoomSyncStore(db).saveLocal("options", buildJsonObject { put("name", "o1"); put("value", "v") })

        repo.disconnect()

        assertNull(repo.account.first())
        assertNull(repo.documentSecret())
        assertNull(RoomSyncStore(db).row("options", "o1"))
    }
}
