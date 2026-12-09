package interloper.io.triliumgo.data.sync

import interloper.io.triliumgo.data.db.AttributeEntity
import interloper.io.triliumgo.data.db.BlobRow
import interloper.io.triliumgo.data.db.BranchEntity
import interloper.io.triliumgo.data.db.EntityChangeRow
import interloper.io.triliumgo.data.db.NoteEntity
import interloper.io.triliumgo.sync.protocol.EntityChange
import interloper.io.triliumgo.sync.protocol.SyncJson
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/** Conversions between wire rows (JSON, blob content as base64) and the Room tables. */
internal object RowMapping {
    fun parse(json: String): JsonObject = SyncJson.parseToJsonElement(json).jsonObject

    fun primaryKey(entityName: String): String? = when (entityName) {
        "notes" -> "noteId"
        "branches" -> "branchId"
        "attributes" -> "attributeId"
        "revisions" -> "revisionId"
        "attachments" -> "attachmentId"
        "blobs" -> "blobId"
        "options" -> "name"
        "etapi_tokens" -> "etapiTokenId"
        else -> null
    }

    // ---- blobs ----

    fun toBlobRow(blobId: String, row: JsonObject): BlobRow {
        val content = row.text("content")?.let(::decode)
        return BlobRow(blobId, content, JsonObject(row - "content").toString())
    }

    fun fromBlobRow(blob: BlobRow): JsonObject {
        val content = blob.content?.let { JsonPrimitive(it.toByteString().base64()) } ?: JsonNull
        return JsonObject(parse(blob.json) + ("content" to content))
    }

    fun blobBytes(row: JsonObject): ByteArray = row.text("content")?.let(::decode) ?: ByteArray(0)

    /** Strict: a page with broken content must fail, not store garbage. */
    private fun decode(base64: String): ByteArray =
        requireNotNull(base64.decodeBase64()) { "Blob content is not base64" }.toByteArray()

    // ---- projections ----

    fun toNote(row: JsonObject): NoteEntity? {
        val noteId = row.text("noteId") ?: return null
        return NoteEntity(
            noteId = noteId,
            title = row.text("title") ?: "",
            type = row.text("type") ?: "text",
            mime = row.text("mime") ?: "",
            isProtected = row.flag("isProtected"),
            isDeleted = row.flag("isDeleted"),
            blobId = row.text("blobId"),
            dateModified = row.text("dateModified"),
            utcDateModified = row.text("utcDateModified"),
        )
    }

    fun toBranch(row: JsonObject): BranchEntity? {
        return BranchEntity(
            branchId = row.text("branchId") ?: return null,
            noteId = row.text("noteId") ?: return null,
            parentNoteId = row.text("parentNoteId") ?: return null,
            notePosition = row.number("notePosition"),
            prefix = row.text("prefix"),
            isExpanded = row.flag("isExpanded"),
            isDeleted = row.flag("isDeleted"),
        )
    }

    fun toAttribute(row: JsonObject): AttributeEntity? {
        return AttributeEntity(
            attributeId = row.text("attributeId") ?: return null,
            noteId = row.text("noteId") ?: return null,
            type = row.text("type") ?: return null,
            name = row.text("name") ?: return null,
            value = row.text("value") ?: "",
            position = row.number("position"),
            isInheritable = row.flag("isInheritable"),
            isDeleted = row.flag("isDeleted"),
        )
    }

    // ---- entity changes ----

    fun toRow(change: EntityChange): EntityChangeRow = EntityChangeRow(
        entityName = change.entityName,
        entityId = change.entityId,
        hash = change.hash,
        isErased = change.isErased,
        utcDateChanged = change.utcDateChanged,
        isSynced = change.isSynced,
        componentId = change.componentId,
        changeId = change.changeId,
        instanceId = change.instanceId,
    )

    fun toChange(row: EntityChangeRow): EntityChange = EntityChange(
        entityName = row.entityName,
        entityId = row.entityId,
        hash = row.hash,
        isErased = row.isErased,
        utcDateChanged = row.utcDateChanged,
        isSynced = row.isSynced,
        componentId = row.componentId,
        changeId = row.changeId,
        instanceId = row.instanceId,
    )

    // ---- JSON values as SQLite wrote them ----

    fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /** SQLite booleans arrive as 0/1; be lenient about true/false too. */
    private fun JsonObject.flag(key: String): Boolean = when (text(key)) {
        "1", "true" -> true
        else -> false
    }

    private fun JsonObject.number(key: String): Int = text(key)?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() } ?: 0
}
