package interloper.io.triliumgo.sync.hash

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Computes the entity hash for a database row (SQLite column names and values), writing each field
 * the way Trilium's JavaScript does when it builds the hash text. See docs/sync-protocol.md section 7.
 *
 * Blobs are not covered here: use [TriliumHashes.blobHash].
 */
public object EntityHashing {
    private enum class Kind {
        /** null -> "null", missing -> "undefined", otherwise the value as text. */
        PLAIN,

        /** Truthiness of the 0/1 column, written "true" / "false". */
        BOOLEAN,

        /** null or "" -> "". */
        EMPTY_IF_NULL,

        /** null or "" -> "auto". */
        AUTO_IF_EMPTY,
    }

    private data class Field(val column: String, val kind: Kind = Kind.PLAIN)

    private val fieldsByEntity: Map<String, List<Field>> = mapOf(
        "notes" to listOf(
            Field("noteId"), Field("title"), Field("isProtected", Kind.BOOLEAN), Field("type"), Field("mime"), Field("blobId"),
        ),
        "branches" to listOf(Field("branchId"), Field("noteId"), Field("parentNoteId"), Field("prefix")),
        "attributes" to listOf(
            Field("attributeId"), Field("noteId"), Field("type"), Field("name"),
            Field("value", Kind.EMPTY_IF_NULL), Field("isInheritable", Kind.BOOLEAN),
        ),
        "revisions" to listOf(
            Field("revisionId"), Field("noteId"), Field("title"), Field("description", Kind.EMPTY_IF_NULL),
            Field("source", Kind.AUTO_IF_EMPTY), Field("isProtected", Kind.BOOLEAN), Field("dateLastEdited"),
            Field("dateCreated"), Field("utcDateLastEdited"), Field("utcDateCreated"), Field("utcDateModified"), Field("blobId"),
        ),
        "attachments" to listOf(
            Field("attachmentId"), Field("ownerId"), Field("role"), Field("mime"), Field("title"), Field("blobId"),
            Field("utcDateScheduledForErasureSince"),
        ),
        "options" to listOf(Field("name"), Field("value")),
        "etapi_tokens" to listOf(
            Field("etapiTokenId"), Field("name"), Field("tokenHash"), Field("utcDateCreated"), Field("utcDateModified"),
            Field("isDeleted", Kind.BOOLEAN),
        ),
    )

    /** Entity tables this object can hash. */
    public val supportedEntities: Set<String> get() = fieldsByEntity.keys

    /** The entity hash of [row] in table [entityName]. */
    public fun hash(entityName: String, row: JsonObject): String {
        val fields = fieldsByEntity[entityName]
            ?: throw IllegalArgumentException("No entity hash defined for '$entityName'")
        return TriliumHashes.entityHash(fields.map { write(row, it) }, isDeleted = truthy(row["isDeleted"]))
    }

    private fun write(row: JsonObject, field: Field): String {
        if (!row.containsKey(field.column)) {
            return when (field.kind) {
                Kind.PLAIN -> "undefined"
                Kind.BOOLEAN -> "false"
                Kind.EMPTY_IF_NULL -> ""
                Kind.AUTO_IF_EMPTY -> "auto"
            }
        }
        val value = row[field.column]
        return when (field.kind) {
            Kind.BOOLEAN -> truthy(value).toString()
            Kind.EMPTY_IF_NULL -> if (value == null || value is JsonNull) "" else jsText(value)
            Kind.AUTO_IF_EMPTY -> {
                val text = if (value == null || value is JsonNull) "" else jsText(value)
                text.ifEmpty { "auto" }
            }
            Kind.PLAIN -> if (value == null || value is JsonNull) "null" else jsText(value)
        }
    }

    /** JavaScript truthiness of a column value: 0, "", null and false are false. */
    internal fun truthy(value: Any?): Boolean {
        if (value == null || value is JsonNull) return false
        if (value !is JsonPrimitive) return true
        if (value.isString) return value.content.isNotEmpty()
        value.booleanOrNull?.let { return it }
        value.doubleOrNull?.let { return it != 0.0 && !it.isNaN() }
        return value.content.isNotEmpty()
    }

    /** A value written as JavaScript would put it in a template string. */
    private fun jsText(value: Any): String {
        if (value !is JsonPrimitive) return value.toString()
        if (value.isString) return value.content
        value.longOrNull?.let { return it.toString() }
        value.doubleOrNull?.let { d ->
            return if (d == Math.floor(d) && !d.isInfinite() && kotlin.math.abs(d) < 1e21) d.toLong().toString() else d.toString()
        }
        return value.content
    }
}
