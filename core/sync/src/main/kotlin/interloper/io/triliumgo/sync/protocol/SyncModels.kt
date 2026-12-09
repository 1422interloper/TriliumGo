package interloper.io.triliumgo.sync.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/** `GET /api/setup/status`. */
@Serializable
public data class SetupStatus(
    val isInitialized: Boolean = false,
    val schemaExists: Boolean = false,
    val syncVersion: Int,
)

/** `GET /api/setup/sync-seed`: the options a new device needs before its first login. */
@Serializable
public data class SyncSeed(
    val options: List<SeedOption>,
    val syncVersion: Int,
) {
    public val documentId: String get() = option("documentId")
    public val documentSecret: String get() = option("documentSecret")

    private fun option(name: String): String =
        options.firstOrNull { it.name == name }?.value
            ?: throw IllegalStateException("Sync seed has no '$name' option")
}

@Serializable
public data class SeedOption(val name: String, val value: String? = null)

/** `POST /api/login/sync` body. */
@Serializable
public data class LoginRequest(val timestamp: String, val syncVersion: Int, val hash: String)

@Serializable
public data class LoginResponse(val instanceId: String, val maxEntityChangeId: Long = 0)

/**
 * One change to one synced row. See docs/sync-protocol.md section 4.
 * Booleans arrive from the server as either true/false or 1/0.
 */
@Serializable
public data class EntityChange(
    val id: Long? = null,
    val entityName: String,
    val entityId: String,
    val hash: String,
    @Serializable(with = LenientBooleanSerializer::class) val isErased: Boolean = false,
    val utcDateChanged: String? = null,
    @Serializable(with = LenientBooleanSerializer::class) val isSynced: Boolean = true,
    val componentId: String? = null,
    val changeId: String? = null,
    val instanceId: String? = null,
)

/**
 * An entity change paired with its row. [entity] is the row as SQLite columns (absent when erased);
 * for `blobs` its `content` is base64, for `note_reordering` it maps branchId to notePosition.
 */
@Serializable
public data class EntityChangeRecord(
    val entityChange: EntityChange,
    val entity: JsonObject? = null,
)

/** `GET /api/sync/changed`. */
@Serializable
public data class ChangedResponse(
    val entityChanges: List<EntityChangeRecord> = emptyList(),
    val lastEntityChangeId: Long,
    val outstandingPullCount: Long = 0,
)

/** `PUT /api/sync/update` body. */
@Serializable
public data class UpdateRequest(
    val entities: List<EntityChangeRecord>,
    val instanceId: String,
)

/** `GET /api/sync/check`: per entity table, per sector (first char of entityId), a hash. */
@Serializable
public data class CheckResponse(
    val entityHashes: Map<String, Map<String, String>> = emptyMap(),
    val maxEntityChangeId: Long = 0,
)

/** `GET /api/sync/stats` (no login needed). */
@Serializable
public data class SyncStats(
    val initialized: Boolean = false,
    val outstandingPullCount: Long = 0,
    val totalPullCount: Long? = null,
    val lastSyncError: String? = null,
)

/** Reads true/false, 1/0 or null (as false); always writes 1/0 like Trilium's database rows. */
public object LenientBooleanSerializer : KSerializer<Boolean> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("interloper.io.triliumgo.LenientBoolean", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: Boolean) {
        encoder.encodeInt(if (value) 1 else 0)
    }

    override fun deserialize(decoder: Decoder): Boolean {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element !is JsonPrimitive) return false
            element.booleanOrNull?.let { return it }
            return element.jsonPrimitive.content.let { it != "0" && it != "" && it != "null" }
        }
        return decoder.decodeInt() != 0
    }
}
