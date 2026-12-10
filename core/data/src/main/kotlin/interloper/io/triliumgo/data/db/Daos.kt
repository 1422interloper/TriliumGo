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
