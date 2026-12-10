package interloper.io.triliumgo.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import interloper.io.triliumgo.account.ServerProbe
import interloper.io.triliumgo.data.db.AttributeEntity
import interloper.io.triliumgo.data.db.NoteEntity
import interloper.io.triliumgo.data.db.TreeItem
import interloper.io.triliumgo.sync.SyncState
import interloper.io.triliumgo.sync.net.SyncException
import interloper.io.triliumgo.ui.connect.ConnectContent
import interloper.io.triliumgo.ui.connect.ConnectUiState
import interloper.io.triliumgo.ui.note.NoteContent
import interloper.io.triliumgo.ui.theme.TriliumGoTheme
import interloper.io.triliumgo.ui.tree.TreeContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ScreensTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `connect button follows the form state and the probe line shows compatibility`() {
        var state by mutableStateHolder(ConnectUiState(url = "notes.example.com", probe = ServerProbe.Compatible(41)))
        compose.setContent { TriliumGoTheme { ConnectContent(state, {}, {}, {}, {}) } }

        compose.onNodeWithText("Found Trilium · sync v41 · compatible").assertIsDisplayed()
        compose.onNodeWithTag("connect").assertIsNotEnabled()
        state = state.copy(password = "pw")
        compose.onNodeWithTag("connect").assertIsEnabled()
    }

    @Test
    fun `tree rows show prefixes, hide protected titles and open children`() {
        val opened = mutableListOf<String>()
        val items = listOf(
            item("n1", "Projects", childCount = 3),
            item("n2", "Compose cheatsheet", prefix = "Ref"),
            item("n3", "c2VjcmV0", isProtected = true),
        )
        compose.setContent {
            TriliumGoTheme {
                TreeContent("Notes", items, SyncState.Idle, null, {}, {}, { id, _ -> opened += id }, {}, {})
            }
        }

        compose.onNodeWithText("Ref: Compose cheatsheet").assertIsDisplayed()
        compose.onNodeWithText("Protected note").assertIsDisplayed()
        compose.onNodeWithTag("children-n1").performClick()
        assertEquals(listOf("n1"), opened)
    }

    @Test
    fun `a rejected secret offers to sign in again`() {
        var reconnects = 0
        val failed = SyncState.Failed(SyncException.Reason.WRONG_PASSWORD, "Incorrect password", Instant.EPOCH)
        compose.setContent { TriliumGoTheme { TreeContent("Notes", emptyList(), failed, null, {}, {}, { _, _ -> }, { reconnects++ }, {}) } }

        compose.onNodeWithText("Sign in again").performClick()
        assertEquals(1, reconnects)
    }

    @Test
    fun `text notes render their HTML and labels show as chips`() {
        val note = NoteEntity("n1", "Shopping", "text", "text/html", false, false, "b1", null, null)
        val label = AttributeEntity("a1", "n1", "label", "todo", "", 10, false, false)
        compose.setContent { TriliumGoTheme { NoteContent(note, listOf(label), "<p>Buy <b>milk</b></p>", {}) } }

        compose.onNodeWithText("Buy milk").assertIsDisplayed()
        compose.onNodeWithText("#todo").assertIsDisplayed()
    }

    @Test
    fun `protected notes are not shown as ciphertext`() {
        val note = NoteEntity("n1", "c2VjcmV0", "text", "text/html", true, false, "b1", null, null)
        compose.setContent { TriliumGoTheme { NoteContent(note, emptyList(), "ZW5jcnlwdGVk", {}) } }

        compose.onNodeWithTag("notice").assertIsDisplayed()
        compose.onNodeWithText("ZW5jcnlwdGVk").assertDoesNotExist()
    }

    @Test
    fun `the new note form creates the chosen type`() {
        var created = 0
        var state by mutableStateHolder(interloper.io.triliumgo.ui.edit.NewNoteUiState())
        compose.setContent {
            TriliumGoTheme {
                interloper.io.triliumgo.ui.edit.NewNoteContent(
                    "Projects", androidx.compose.foundation.text.input.TextFieldState(), state, {},
                    { state = state.copy(type = it) }, {}, { created++ },
                )
            }
        }

        compose.onNodeWithText("Projects").assertIsDisplayed()
        compose.onNodeWithTag("type-code").performClick()
        compose.onNodeWithText("Kotlin").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Create code note").performScrollTo().performClick()
        assertEquals(1, created)
    }

    @Test
    fun `a conflict shows both sides and keeps the chosen one`() {
        val kept = mutableListOf<Boolean>()
        val conflict = interloper.io.triliumgo.data.sync.ParkedConflict("notes", "n1", null, null, "2026-12-10 09:44:00.000Z")
        val view = interloper.io.triliumgo.ui.conflict.ConflictView(
            conflict,
            phone = interloper.io.triliumgo.ui.conflict.ConflictSide("Sourdough", "<p>Feed at <b>9pm</b></p>", "text", "2026-12-10 09:42:00.000Z"),
            server = interloper.io.triliumgo.ui.conflict.ConflictSide("Sourdough", "<p>Feed at 8pm</p>", "text", "2026-12-10 09:44:00.000Z"),
        )
        compose.setContent {
            TriliumGoTheme {
                interloper.io.triliumgo.ui.conflict.ConflictsContent(
                    interloper.io.triliumgo.ui.conflict.ConflictsUiState(loading = false, conflicts = listOf(view)), {}, {},
                    { _, phone -> kept += phone },
                )
            }
        }

        compose.onNodeWithText("Feed at 9pm").assertIsDisplayed()
        compose.onNodeWithText("Feed at 8pm").assertIsDisplayed()
        compose.onNodeWithText("· newer", substring = true).assertTextContains("Server", substring = true)
        compose.onNodeWithTag("keepPhone").performScrollTo().performClick()
        assertEquals(listOf(true), kept)
    }

    @Test
    fun `the tree offers a new note and points at waiting conflicts`() {
        var reviewed = 0
        compose.setContent {
            TriliumGoTheme {
                TreeContent("Notes", emptyList(), SyncState.Idle, null, {}, {}, { _, _ -> }, {}, {}, conflicts = 2, onOpenConflicts = { reviewed++ })
            }
        }
        compose.onNodeWithTag("newNote").assertIsDisplayed()
        compose.onNodeWithText("2 edits clash", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("reviewConflicts").performClick()
        assertEquals(1, reviewed)
    }

    @Test
    fun `only unprotected text and code notes offer editing`() {
        val text = NoteEntity("n1", "T", "text", "text/html", false, false, "b1", null, null)
        compose.setContent { TriliumGoTheme { NoteContent(text, emptyList(), "<p>x</p>", {}) } }
        compose.onNodeWithTag("edit").assertIsDisplayed()
        assertEquals(false, interloper.io.triliumgo.ui.note.isEditable(text.copy(isProtected = true)))
        assertEquals(false, interloper.io.triliumgo.ui.note.isEditable(text.copy(type = "canvas")))
    }

    private fun item(id: String, title: String, prefix: String? = null, childCount: Int = 0, isProtected: Boolean = false) =
        TreeItem(id, "root_$id", title, "text", "text/html", isProtected, prefix, 10, false, childCount)
}

private fun <T> mutableStateHolder(initial: T) = androidx.compose.runtime.mutableStateOf(initial)
