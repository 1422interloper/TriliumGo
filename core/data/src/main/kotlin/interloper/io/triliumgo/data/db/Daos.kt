package interloper.io.triliumgo.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Everything RoomSyncStore reads and writes. Not for the screens. */
@Dao
internal interface SyncDao {
    @Query("SELECT value FROM sync_state WHERE name = :name")
    suspend fun state(name: String): String?

    @Upsert
    suspend fun putState(row: SyncStateRow)

    // ---- entity_changes ----

    @Query("SELECT * FROM entity_changes WHERE entityName = :entityName AND entityId = :entityId")
    suspend fun change(entityName: String, entityId: String): EntityChangeRow?

    /** Callers keep [changeIds] under SQLite's 999-parameter limit on older Android. */
    @Query("SELECT changeId FROM entity_changes WHERE changeId IN (:changeIds)")
    suspend fun knownChangeIds(changeIds: List<String>): List<String>

    /** Replaces the entity's previous change, so the new row gets a new localId. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putChange(row: EntityChangeRow): Long

    @Query(
        """SELECT * FROM entity_changes c
           WHERE c.localId > :afterId AND c.isSynced = 1
             AND NOT EXISTS (SELECT 1 FROM parked_conflicts p WHERE p.entityName = c.entityName AND p.entityId = c.entityId)
           ORDER BY c.localId LIMIT :limit""",
    )
    suspend fun outgoing(afterId: Long, limit: Int): List<EntityChangeRow>

    @Query("SELECT entityName, entityId, hash, isErased FROM entity_changes WHERE isSynced = 1")
    suspend fun hashRows(): List<HashRowView>

    /** substr() compares case-sensitively; LIKE would mix sector "a" with "A". */
    @Query("SELECT * FROM entity_changes WHERE entityName = :entityName AND substr(entityId, 1, 1) = :sector")
    suspend fun changesInSector(entityName: String, sector: String): List<EntityChangeRow>

    @Query("SELECT * FROM entity_changes WHERE entityName = :entityName ORDER BY localId")
    suspend fun changesOf(entityName: String): List<EntityChangeRow>

    // ---- rows ----

    @Query("SELECT json FROM sync_rows WHERE entityName = :entityName AND entityId = :entityId")
    suspend fun rowJson(entityName: String, entityId: String): String?

    @Upsert
    suspend fun putRow(row: SyncRow)

    @Query("DELETE FROM sync_rows WHERE entityName = :entityName AND entityId = :entityId")
    suspend fun deleteRow(entityName: String, entityId: String)

    @Query("SELECT * FROM blobs WHERE blobId = :blobId")
    suspend fun blob(blobId: String): BlobRow?

    @Upsert
    suspend fun putBlob(row: BlobRow)

    @Query("DELETE FROM blobs WHERE blobId = :blobId")
    suspend fun deleteBlob(blobId: String)

    @Query("SELECT blobId FROM blobs")
    suspend fun blobIds(): List<String>

    @Query("DELETE FROM blobs WHERE blobId IN (:blobIds)")
    suspend fun deleteBlobs(blobIds: List<String>)

    @Query("DELETE FROM entity_changes WHERE entityName = 'blobs' AND entityId IN (:blobIds)")
    suspend fun deleteBlobChanges(blobIds: List<String>)

    /**
     * The text after `"blobId":"` in every row that can point at a blob (notes, attachments,
     * revisions, parked server versions); cut at the closing quote to get the id. Rows are stored as
     * compact JSON, and inside a JSON string that sequence would have escaped quotes, so only the
     * real key matches. Cheaper than parsing every row.
     */
    @Query(
        """SELECT substr(json, instr(json, '"blobId":"') + 10, 64) FROM sync_rows
        WHERE entityName IN ('notes', 'attachments', 'revisions') AND instr(json, '"blobId":"') > 0
        UNION ALL
        SELECT substr(remoteEntity, instr(remoteEntity, '"blobId":"') + 10, 64) FROM parked_conflicts
        WHERE instr(remoteEntity, '"blobId":"') > 0""",
    )
    suspend fun blobReferences(): List<String>

    /** Whether any row that can point at a blob contains [needle] (`"blobId":"<id>"`). */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM sync_rows WHERE entityName IN ('notes', 'attachments', 'revisions') AND instr(json, :needle) > 0)
        OR EXISTS(SELECT 1 FROM parked_conflicts WHERE instr(remoteEntity, :needle) > 0)""",
    )
    suspend fun isBlobReferenced(needle: String): Boolean

    /** Rows of [entityName] containing [needle], e.g. `"noteId":"abc"`; callers re-check the parsed row. */
    @Query("SELECT json FROM sync_rows WHERE entityName = :entityName AND instr(json, :needle) > 0")
    suspend fun rowsContaining(entityName: String, needle: String): List<String>

    @Query(
        """SELECT COALESCE(MAX(notePosition), 0) FROM branches
        WHERE parentNoteId = :parentNoteId AND isDeleted = 0 AND noteId != '_hidden'""",
    )
    suspend fun maxChildPosition(parentNoteId: String): Int

    @Query(
        """SELECT COALESCE(MIN(notePosition), 0) FROM branches
        WHERE parentNoteId = :parentNoteId AND isDeleted = 0 AND noteId != '_hidden'""",
    )
    suspend fun minChildPosition(parentNoteId: String): Int

    /** Trilium's isLabelTruthy, for the note's own labels: present, and not set to "false". */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM attributes WHERE noteId = :noteId AND type = 'label' AND name = :name
        AND isDeleted = 0 AND value != 'false')""",
    )
    suspend fun hasTruthyLabel(noteId: String, name: String): Boolean

    // ---- projections ----

    @Upsert
    suspend fun putNote(row: NoteEntity)

    @Query("DELETE FROM notes WHERE noteId = :noteId")
    suspend fun deleteNote(noteId: String)

    @Upsert
    suspend fun putBranch(row: BranchEntity)

    @Query("DELETE FROM branches WHERE branchId = :branchId")
    suspend fun deleteBranch(branchId: String)

    @Upsert
    suspend fun putAttribute(row: AttributeEntity)

    @Query("DELETE FROM attributes WHERE attributeId = :attributeId")
    suspend fun deleteAttribute(attributeId: String)

    // ---- parked conflicts ----

    @Upsert
    suspend fun putParked(row: ParkedConflictRow)

    @Query("SELECT * FROM parked_conflicts WHERE entityName = :entityName AND entityId = :entityId")
    suspend fun parked(entityName: String, entityId: String): ParkedConflictRow?

    @Query("SELECT * FROM parked_conflicts ORDER BY entityName, entityId")
    suspend fun allParked(): List<ParkedConflictRow>

    @Query("DELETE FROM parked_conflicts WHERE entityName = :entityName AND entityId = :entityId")
    suspend fun deleteParked(entityName: String, entityId: String)

    @Query("SELECT COUNT(*) FROM parked_conflicts")
    suspend fun parkedCount(): Int

    @Query("SELECT COUNT(*) FROM parked_conflicts")
    fun observeParkedCount(): Flow<Int>
}

/** Read-only queries for the screens. Deleted notes and branches are left out. */
@Dao
public interface NoteDao {
    @Query(
        """SELECT n.noteId, b.branchId, n.title, n.type, n.mime, n.isProtected, b.prefix, b.notePosition, b.isExpanded,
                  (SELECT COUNT(*) FROM branches c WHERE c.parentNoteId = n.noteId AND c.isDeleted = 0) AS childCount
           FROM branches b JOIN notes n ON n.noteId = b.noteId
           WHERE b.parentNoteId = :parentNoteId AND b.isDeleted = 0 AND n.isDeleted = 0
             AND n.noteId != '_hidden'
           ORDER BY b.notePosition""",
    )
    /** Children of [parentNoteId], leaving out Trilium's internal "_hidden" subtree as the desktop does. */
    public fun children(parentNoteId: String): Flow<List<TreeItem>>

    @Query("SELECT * FROM notes WHERE noteId = :noteId AND isDeleted = 0")
    public fun note(noteId: String): Flow<NoteEntity?>

    @Query("SELECT * FROM attributes WHERE noteId = :noteId AND isDeleted = 0 ORDER BY position")
    public fun attributes(noteId: String): Flow<List<AttributeEntity>>

    /** A note's stored content (encrypted while the note is protected). */
    @Query("SELECT content FROM blobs WHERE blobId = :blobId")
    public fun blobContent(blobId: String): Flow<ByteArray?>

    @Query("SELECT COUNT(*) FROM notes WHERE isDeleted = 0")
    public fun noteCount(): Flow<Int>
}
