package interloper.io.triliumgo.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// ---- Sync tables: what the protocol needs, stored as received ----

/**
 * One row per synced entity except blobs: Trilium's SQLite columns as JSON, exactly as received
 * (docs/sync-protocol.md section 9). Columns a newer server adds travel back unchanged.
 */
@Entity(tableName = "sync_rows", primaryKeys = ["entityName", "entityId"])
internal data class SyncRow(
    val entityName: String,
    val entityId: String,
    val json: String,
)

/** Blob content as bytes; [json] holds the other columns. */
@Entity(tableName = "blobs")
internal class BlobRow(
    @PrimaryKey val blobId: String,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val content: ByteArray?,
    val json: String,
)

/**
 * Trilium's entity_changes, one row per entity. Recording a new change replaces the row and so
 * gives it a new, higher [localId]: the push cursor counts these.
 */
@Entity(
    tableName = "entity_changes",
    indices = [Index(value = ["entityName", "entityId"], unique = true), Index("changeId")],
)
internal data class EntityChangeRow(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0,
    val entityName: String,
    val entityId: String,
    val hash: String,
    val isErased: Boolean,
    val utcDateChanged: String?,
    val isSynced: Boolean,
    val componentId: String?,
    val changeId: String?,
    val instanceId: String?,
)

/** A pulled change held back because it collides with an unsent local edit. */
@Entity(tableName = "parked_conflicts", primaryKeys = ["entityName", "entityId"])
internal data class ParkedConflictRow(
    val entityName: String,
    val entityId: String,
    /** The remote EntityChange as JSON, stamped with the server's instanceId. */
    val remoteChange: String,
    val remoteEntity: String?,
)

/** Cursors and the instanceId. */
@Entity(tableName = "sync_state")
internal data class SyncStateRow(
    @PrimaryKey val name: String,
    val value: String,
)

internal data class HashRowView(
    val entityName: String,
    val entityId: String,
    val hash: String,
    val isErased: Boolean,
)

// ---- Projections: typed copies of the synced rows that the screens query ----

@Entity(tableName = "notes")
public data class NoteEntity(
    @PrimaryKey val noteId: String,
    /** Encrypted (base64) while [isProtected] and no protected session is open. */
    val title: String,
    val type: String,
    val mime: String,
    val isProtected: Boolean,
    val isDeleted: Boolean,
    val blobId: String?,
    val dateModified: String?,
    val utcDateModified: String?,
)

@Entity(tableName = "branches", indices = [Index("parentNoteId"), Index("noteId")])
public data class BranchEntity(
    @PrimaryKey val branchId: String,
    val noteId: String,
    val parentNoteId: String,
    val notePosition: Int,
    val prefix: String?,
    val isExpanded: Boolean,
    val isDeleted: Boolean,
)

@Entity(tableName = "attributes", indices = [Index("noteId"), Index(value = ["type", "name"])])
public data class AttributeEntity(
    @PrimaryKey val attributeId: String,
    val noteId: String,
    /** "label" or "relation". */
    val type: String,
    val name: String,
    /** For a relation, the target noteId. */
    val value: String,
    val position: Int,
    val isInheritable: Boolean,
    val isDeleted: Boolean,
)

/** A child in the note tree, as the tree screen shows it. */
public data class TreeItem(
    val noteId: String,
    val branchId: String,
    val title: String,
    val type: String,
    val mime: String,
    val isProtected: Boolean,
    val prefix: String?,
    val notePosition: Int,
    val isExpanded: Boolean,
    val childCount: Int,
)
