package interloper.io.triliumgo.ui.edit

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import interloper.io.triliumgo.FakeAccounts
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.edit.NoteWriter
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.SyncManager
import interloper.io.triliumgo.ui.theme.TriliumGoTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** The editor's view model against a real (in-memory) database: modes, autosave and clashes. */
@RunWith(RobolectricTestRunner::class)
class EditorTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var db: TriliumDatabase
    private lateinit var store: RoomSyncStore
    private lateinit var writer: NoteWriter
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() = runBlocking {
        db = TriliumDatabase.inMemory(ApplicationProvider.getApplicationContext())
        store = RoomSyncStore(db)
        writer = NoteWriter(db, store)
        store.saveLocal("notes", buildJsonObject {
            put("noteId", "root"); put("title", "root"); put("isProtected", 0); put("type", "text"); put("mime", "text/html")
            put("blobId", JsonNull); put("isDeleted", 0); put("deleteId", JsonNull)
            put("dateCreated", "2020-01-01 00:00:00.000+0000"); put("dateModified", "2020-01-01 00:00:00.000+0000")
            put("utcDateCreated", "2020-01-01 00:00:00.000Z"); put("utcDateModified", "2020-01-01 00:00:00.000Z")
        })
    }

    @After
    fun tearDown() {
        appScope.cancel()
        db.close()
    }

    private fun open(noteId: String): EditorViewModel {
        val vm = EditorViewModel(noteId, db.noteDao(), writer, SyncManager(FakeAccounts(), store, OkHttpClient()), appScope)
        lastVm = vm
        compose.setContent {
            TriliumGoTheme {
                EditorContent(vm.state.collectAsStateValue(), vm.title, vm.source, vm.rich, {}, vm::showSource, vm::showRich, vm::keepMine, vm::useTheirs)
            }
        }
        waitFor { !vm.state.value.loading }
        return vm
    }

    private fun content(noteId: String) = runBlocking {
        db.noteDao().note(noteId).first()!!.blobId!!.let { db.noteDao().blobContent(it).first()!!.decodeToString() }
    }

    private fun title(noteId: String) = runBlocking { db.noteDao().note(noteId).first()!!.title }

    /**
     * Runs the main looper until [condition] holds. The view model works on the main looper, which
     * Robolectric only advances when asked; the database and saves run on other threads.
     */
    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out; editor state ${'$'}{lastVm?.state?.value}" }
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
    }

    private var lastVm: EditorViewModel? = null

    /** Lets the 1.5 s autosave delay pass on the main looper, then waits for the save itself. */
    private fun autosave(vm: EditorViewModel) {
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        waitFor { vm.state.value.status == SaveStatus.SAVED }
    }

    @Test
    fun `a simple text note opens formatted and autosaves title edits`() = runBlocking {
        val id = writer.createNote("root", "Groceries", "text", "text/html", "<p>milk</p>")
        val vm = open(id)

        assertEquals(EditMode.RICH, vm.state.value.mode)
        compose.onNodeWithTag("richEditor").assertExists()
        compose.onNodeWithTag("title").performTextReplacement("Weekly groceries")
        autosave(vm)

        assertEquals("Weekly groceries", title(id))
        assertEquals("<p>milk</p>", content(id))
    }

    @Test
    fun `typing and bold in the formatted editor are saved as Trilium HTML`() = runBlocking {
        val id = writer.createNote("root", "Note", "text", "text/html", "<p>old</p>")
        val vm = open(id)

        compose.onNodeWithTag("richEditor").performTextReplacement("fresh bread")
        ShadowLooper.idleMainLooper()
        compose.runOnIdle { vm.rich.selection = androidx.compose.ui.text.TextRange(0, 5) }
        compose.onNodeWithTag("format-Bold").performClick()
        autosave(vm)

        assertEquals("<p><strong>fresh</strong> bread</p>", content(id))
    }

    @Test
    fun `switching a formatted note to HTML source keeps autosaving`() = runBlocking {
        val id = writer.createNote("root", "Note", "text", "text/html", "<p>one</p>")
        val vm = open(id)

        compose.runOnIdle { vm.showSource() }
        compose.onNodeWithTag("sourceEditor").performTextReplacement("<p>one</p><p>two</p>")
        autosave(vm)

        assertEquals("<p>one</p><p>two</p>", content(id))
    }

    @Test
    fun `a note with a table opens as HTML source, and its edits are saved verbatim`() = runBlocking {
        val table = "<figure class=\"table\"><table><tbody><tr><td>1</td></tr></tbody></table></figure>"
        val id = writer.createNote("root", "Table", "text", "text/html", table)
        val vm = open(id)

        assertEquals(EditMode.SOURCE, vm.state.value.mode)
        compose.onNodeWithText("can't keep yet", substring = true).assertExists()
        compose.onNodeWithTag("sourceEditor").performTextInput("<p>after</p>")
        autosave(vm)

        assertTrue(content(id).contains("<td>1</td>"))
        assertTrue(content(id).contains("<p>after</p>"))
    }

    @Test
    fun `code notes are edited as plain text`() = runBlocking {
        val id = writer.createNote("root", "Script", "code", "text/x-kotlin", "val a = 1")
        val vm = open(id)

        assertEquals(EditMode.CODE, vm.state.value.mode)
        compose.onNodeWithTag("sourceEditor").performTextReplacement("val a = 2\nprintln(a)")
        autosave(vm)

        assertEquals("val a = 2\nprintln(a)", content(id))
    }

    @Test
    fun `a version arriving mid-edit is never overwritten silently`() = runBlocking {
        val id = writer.createNote("root", "Plan", "code", "text/plain", "v1")
        val vm = open(id)
        // A sync lands another version while the editor is open.
        val arrived = writer.updateContent(id, "from the desktop", db.noteDao().note(id).first()!!.blobId)
        assertTrue(arrived is NoteWriter.SaveResult.Saved)

        compose.onNodeWithTag("sourceEditor").performTextReplacement("from the phone")
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        waitFor { vm.state.value.clash }
        assertEquals("from the desktop", content(id))

        compose.onNodeWithTag("keepMine").performClick()
        waitFor { content(id) == "from the phone" }
        val revisions = runBlocking { store.revisions(id) }
        assertEquals("the desktop version is kept as a revision", 1, revisions.size)
    }
}

@androidx.compose.runtime.Composable
private fun <T> kotlinx.coroutines.flow.StateFlow<T>.collectAsStateValue(): T = collectAsState().value
