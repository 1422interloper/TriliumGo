package interloper.io.triliumgo.data.edit

import androidx.room.withTransaction
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.sync.ParkedConflict
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.data.sync.RowMapping
import interloper.io.triliumgo.data.sync.RowMapping.flag
import interloper.io.triliumgo.data.sync.RowMapping.text
import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.hash.TriliumHashes
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.ByteString.Companion.toByteString
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Local edits, written the way Trilium writes them so the server accepts the rows as its own
 * (docs/sync-protocol.md section 10):
 * content goes into a new content-addressed blob, the old blob is dropped once nothing uses it, and
 * a revision of the previous version is kept on Trilium's schedule.
 *
 * Every row carries exactly Trilium's columns: the server skips a synced row with an unknown column
 * (it only logs it), so a stray field would lose the edit without an error here.
 *
 * Protected notes can't be written: their titles and content are encrypted with a key the app
 * doesn't have yet.
 */
public class NoteWriter(
    private val db: TriliumDatabase,
    private val store: RoomSyncStore,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    public sealed interface SaveResult {
        /** Saved; the note's content is now [blobId]. */
        public data class Saved(val blobId: String) : SaveResult

        /** The note no longer holds the version the editor started from: a sync brought another. */
        public data class ChangedElsewhere(val currentBlobId: String?) : SaveResult

        /** The note is gone (deleted elsewhere) or protected. */
        public data object NotWritable : SaveResult
    }

    /** Creates a note under [parentNoteId], after its other children (or first, with #newNotesOnTop). Returns its id. */
    public suspend fun createNote(parentNoteId: String, title: String, type: String, mime: String, content: String): String =
        db.withTransaction {
            requireNotNull(store.row("notes", parentNoteId)) { "No parent note $parentNoteId" }
            val stamp = stamp()
            val noteId = EntityIds.newEntityId()
            val blobId = saveBlob(content.encodeToByteArray(), stamp)
            store.saveLocal(
                "notes",
                buildJsonObject {
                    put("noteId", noteId); put("title", title); put("isProtected", 0); put("type", type); put("mime", mime)
                    put("blobId", blobId); put("isDeleted", 0); put("deleteId", JsonNull)
                    put("dateCreated", stamp.local); put("dateModified", stamp.local)
                    put("utcDateCreated", stamp.utc); put("utcDateModified", stamp.utc)
                },
                stamp.utc,
            )
            val dao = db.syncDao()
            val position = if (dao.hasTruthyLabel(parentNoteId, "newNotesOnTop")) {
                dao.minChildPosition(parentNoteId) - POSITION_STEP
            } else {
                dao.maxChildPosition(parentNoteId) + POSITION_STEP
            }
            store.saveLocal(
                "branches",
                buildJsonObject {
                    // Trilium's branch id for a parent and child is always this.
                    put("branchId", "${parentNoteId}_$noteId"); put("noteId", noteId); put("parentNoteId", parentNoteId)
                    put("notePosition", position); put("prefix", JsonNull); put("isExpanded", 0); put("isDeleted", 0)
                    put("deleteId", JsonNull); put("utcDateModified", stamp.utc)
                },
                stamp.utc,
            )
            noteId
        }

    /**
     * Replaces the note's content. [expectedBlobId] is the version the editor loaded; if the note
     * holds another by now, nothing is written and [SaveResult.ChangedElsewhere] says so.
     */
    public suspend fun updateContent(noteId: String, content: String, expectedBlobId: String?): SaveResult = db.withTransaction {
        val note = writableNote(noteId) ?: return@withTransaction SaveResult.NotWritable
        val current = note.text("blobId")
        if (current != expectedBlobId) return@withTransaction SaveResult.ChangedElsewhere(current)
        val bytes = content.encodeToByteArray()
        val newBlobId = TriliumHashes.blobId(bytes)
        if (newBlobId == current) return@withTransaction SaveResult.Saved(newBlobId)

        saveRevisionIfNeeded(note)
        val stamp = stamp()
        val blobId = saveBlob(bytes, stamp)
        store.saveLocal("notes", note.with("blobId" to blobId, "dateModified" to stamp.local, "utcDateModified" to stamp.utc), stamp.utc)
        current?.let { store.deleteBlobIfUnused(it) }
        SaveResult.Saved(blobId)
    }

    /** Renames the note; false if it can't be written. */
    public suspend fun rename(noteId: String, title: String): Boolean = db.withTransaction {
        val note = writableNote(noteId) ?: return@withTransaction false
        if (note.text("title") == title) return@withTransaction true
        val stamp = stamp()
        store.saveLocal("notes", note.with("title" to title, "dateModified" to stamp.local, "utcDateModified" to stamp.utc), stamp.utc)
        true
    }

    /** Keeps [content] as a revision of the note without changing the note, e.g. the losing side of a clash. */
    public suspend fun saveAsRevision(noteId: String, title: String, content: String): Unit = db.withTransaction {
        val note = writableNote(noteId) ?: return@withTransaction
        val stamp = stamp()
        val blobId = saveBlob(content.encodeToByteArray(), stamp)
        saveRevision(note.with("title" to title, "blobId" to blobId, "dateModified" to stamp.local, "utcDateModified" to stamp.utc), stamp)
    }

    /** Keeps the note's current version as a revision, before saving over a version the editor never saw. */
    public suspend fun keepCurrentAsRevision(noteId: String): Unit = db.withTransaction {
        writableNote(noteId)?.let { saveRevision(it, stamp()) }
    }

    /**
     * Settles a parked conflict, first keeping the losing version of a note as a revision when
     * [keepOtherAsRevision] is set, the way Trilium keeps the other side of a save conflict.
     */
    public suspend fun resolve(conflict: ParkedConflict, keepLocal: Boolean, keepOtherAsRevision: Boolean): Unit = db.withTransaction {
        val loser = if (keepLocal) conflict.remote else conflict.local
        if (keepOtherAsRevision && conflict.entityName == "notes" && loser != null) saveRevision(loser, stamp())
        if (keepLocal) {
            store.resolveKeepLocal(conflict.entityName, conflict.entityId)
        } else {
            store.resolveKeepRemote(conflict.entityName, conflict.entityId)
            conflict.local?.text("blobId")?.let { store.deleteBlobIfUnused(it) }
        }
    }

    // ---- Internals ----

    private suspend fun writableNote(noteId: String): JsonObject? =
        store.row("notes", noteId)?.takeUnless { it.flag("isDeleted") || it.flag("isProtected") }

    private suspend fun saveBlob(bytes: ByteArray, stamp: Stamp): String {
        val blobId = TriliumHashes.blobId(bytes)
        // Content-addressed: an existing blob with this id already holds these bytes.
        if (store.row("blobs", blobId) == null) {
            store.saveLocal(
                "blobs",
                buildJsonObject {
                    put("blobId", blobId); put("content", bytes.toByteString().base64()); put("textRepresentation", JsonNull)
                    put("dateModified", stamp.local); put("utcDateModified", stamp.utc)
                },
                stamp.utc,
            )
        }
        return blobId
    }

    /**
     * Trilium's saveRevisionIfNeeded: snapshot the note before a change unless it is younger than
     * the snapshot interval or already has a revision from within it. The note's own
     * #disableVersioning label is honoured; inherited labels aren't resolved yet.
     */
    private suspend fun saveRevisionIfNeeded(note: JsonObject) {
        val noteId = note.text("noteId") ?: return
        if (note.text("type") in setOf("file", "image") || db.syncDao().hasTruthyLabel(noteId, "disableVersioning")) return
        val now = clock.instant()
        val interval = Duration.ofSeconds(snapshotIntervalSeconds())
        val cutoff = SyncAuth.utcTimestamp(Clock.fixed(now - interval, ZoneId.of("UTC")))
        val recent = db.syncDao().rowsContaining("revisions", "\"noteId\":\"$noteId\"").map(RowMapping::parse)
            .any { it.text("noteId") == noteId && (it.text("utcDateCreated") ?: "") >= cutoff }
        val created = note.text("utcDateCreated")?.let(::parseUtc) ?: return
        if (!recent && Duration.between(created, now) >= interval) saveRevision(note, stamp())
    }

    private suspend fun snapshotIntervalSeconds(): Long =
        store.row("options", "revisionSnapshotTimeInterval")?.text("value")?.toLongOrNull() ?: DEFAULT_SNAPSHOT_INTERVAL

    /** A revision holding [note]'s title and content; content is shared by blobId, not copied. */
    private suspend fun saveRevision(note: JsonObject, stamp: Stamp) {
        val row = buildJsonObject {
            put("revisionId", EntityIds.newEntityId())
            put("noteId", note.text("noteId")); put("type", note.text("type") ?: ""); put("mime", note.text("mime") ?: "")
            put("title", note.text("title") ?: ""); put("description", ""); put("source", "auto")
            put("isProtected", if (note.flag("isProtected")) 1 else 0)
            put("blobId", note.text("blobId"))
            put("utcDateLastEdited", note.text("utcDateModified") ?: stamp.utc); put("utcDateCreated", stamp.utc)
            put("utcDateModified", stamp.utc)
            put("dateLastEdited", note.text("dateModified") ?: stamp.local); put("dateCreated", stamp.local)
        }
        store.saveLocal("revisions", row, stamp.utc)
    }

    private fun JsonObject.with(vararg values: Pair<String, String>): JsonObject =
        JsonObject(this + values.map { (k, v) -> k to JsonPrimitive(v) })

    private class Stamp(val utc: String, val local: String)

    private fun stamp(): Stamp = Stamp(
        utc = SyncAuth.utcTimestamp(clock),
        local = ZonedDateTime.ofInstant(clock.instant(), zone()).format(LOCAL_FORMAT),
    )

    private companion object {
        const val POSITION_STEP = 10
        const val DEFAULT_SNAPSHOT_INTERVAL = 600L

        /** Trilium's local date-time, e.g. 2026-12-10 09:49:00.000+0100. */
        val LOCAL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSZ")

        fun parseUtc(text: String): Instant? = runCatching { Instant.parse(text.replace(' ', 'T')) }.getOrNull()
    }
}
