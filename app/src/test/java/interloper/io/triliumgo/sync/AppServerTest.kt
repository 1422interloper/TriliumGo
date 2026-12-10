package interloper.io.triliumgo.sync

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import interloper.io.triliumgo.FakeSecretStore
import interloper.io.triliumgo.account.ConnectResult
import interloper.io.triliumgo.account.DefaultAccountRepository
import interloper.io.triliumgo.account.ServerProbe
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.engine.SyncResult
import interloper.io.triliumgo.sync.testing.EtapiTestClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The app's own wiring (account repository, sync manager, Room, the screens' queries) against a
 * real Trilium server. Skipped unless scripts/trilium-it.sh passes a server address.
 */
@RunWith(RobolectricTestRunner::class)
class AppServerTest {
    @get:Rule val folder = TemporaryFolder()
    private val url: String? = System.getProperty("trilium.it.url")
    private val password: String = System.getProperty("trilium.it.password") ?: "it-password"
    private lateinit var db: TriliumDatabase
    private lateinit var accounts: DefaultAccountRepository
    private lateinit var manager: SyncManager

    @Before
    fun setUp() {
        assumeTrue("No Trilium test server; run scripts/trilium-it.sh", url != null)
        db = TriliumDatabase.inMemory(ApplicationProvider.getApplicationContext())
        val dataStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
            File(folder.root, "settings.preferences_pb")
        }
        val http = OkHttpClient()
        accounts = DefaultAccountRepository(dataStore, FakeSecretStore(), db, http)
        manager = SyncManager(accounts, RoomSyncStore(db), http)
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun `connect, sync and browse what the server has`() = runBlocking {
        val etapi = EtapiTestClient(url!!, password)
        val noteId = etapi.noteId(etapi.createNote("root", "Seen on the phone", "text", "<p>Hello <strong>phone</strong></p>"))
        etapi.createNote(noteId, "A child", "code", "println(1)", mime = "text/x-kotlin")

        assertEquals(ServerProbe.Compatible(41), accounts.probe(url))
        assertTrue(accounts.connect(url, password, null) is ConnectResult.Connected)

        val state = manager.sync()
        assertTrue("$state", state is SyncState.Done && state.result.outcome == SyncResult.Outcome.SUCCESS)

        val dao = db.noteDao()
        val item = dao.children("root").first().single { it.noteId == noteId }
        assertEquals("Seen on the phone", item.title)
        assertEquals(1, item.childCount)
        assertTrue("_hidden must not show", dao.children("root").first().none { it.noteId == "_hidden" })
        val blobId = dao.note(noteId).first()!!.blobId!!
        assertEquals("<p>Hello <strong>phone</strong></p>", dao.blobContent(blobId).first()!!.toString(Charsets.UTF_8))
        assertEquals("A child", dao.children(noteId).first().single().title)
    }

    @Test
    fun `a wrong password never gets as far as syncing`() = runBlocking {
        val result = accounts.connect(url!!, "not-the-password", null)
        assertTrue(result is ConnectResult.Failed)
        val state = manager.sync()
        assertTrue(state is SyncState.Failed)
    }
}
