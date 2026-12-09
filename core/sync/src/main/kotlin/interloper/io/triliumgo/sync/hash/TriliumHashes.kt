package interloper.io.triliumgo.sync.hash

import interloper.io.triliumgo.sync.SyncConstants
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64

/**
 * The fingerprints Trilium uses to compare data between devices.
 * See docs/sync-protocol.md section 7.
 */
public object TriliumHashes {
    private val base64 = Base64.getEncoder()

    /** Base64 of SHA-1 over the NFC-normalised UTF-8 text. */
    public fun sha1Base64(text: String): String {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        val digest = MessageDigest.getInstance("SHA-1").digest(normalized.toByteArray(Charsets.UTF_8))
        return base64.encodeToString(digest)
    }

    /**
     * Entity hash: first 10 characters of [sha1Base64] over "|f1|f2..." plus "|deleted" for a
     * soft-deleted row. [fields] must already be written the JavaScript way (see [EntityHashing]).
     */
    public fun entityHash(fields: List<String>, isDeleted: Boolean): String {
        val text = buildString {
            for (field in fields) append('|').append(field)
            if (isDeleted) append("|deleted")
        }
        return sha1Base64(text).substring(0, 10)
    }

    /**
     * Blob hash (not truncated). [content] is the stored bytes; they're decoded as UTF-8 the way the
     * server turns a stored blob into text. [textRepresentation] only counts when non-empty.
     */
    public fun blobHash(blobId: String, content: ByteArray, textRepresentation: String?): String {
        val text = buildString {
            append(blobId).append('|').append(String(content, Charsets.UTF_8))
            if (!textRepresentation.isNullOrEmpty()) append('|').append(textRepresentation)
        }
        return sha1Base64(text)
    }

    /**
     * blobId for [plaintext]: first 15 bytes of its SHA-512, base64 (20 chars), '+' to 'X', '/' to 'Y'.
     * Protected content is prefixed first so it never shares a blobId with the same text unprotected.
     */
    public fun blobId(plaintext: ByteArray, isProtected: Boolean = false): String {
        val sha512 = MessageDigest.getInstance("SHA-512")
        if (isProtected) sha512.update(SyncConstants.PROTECTED_BLOB_PREFIX.toByteArray(Charsets.UTF_8))
        val digest = sha512.digest(plaintext)
        return base64.encodeToString(digest.copyOf(15)).replace('+', 'X').replace('/', 'Y')
    }

    /** One row of entity_changes as the integrity check sees it. */
    public data class HashRow(val entityName: String, val entityId: String, val hash: String, val isErased: Boolean)

    /**
     * Sector hashes for the integrity check: rows grouped by entity table, then by the first character
     * of entityId; each group is "hash + (1|0 for erased)" concatenated in entityId order, then hashed.
     * Pass only synced rows; note_reordering rows are dropped here.
     */
    public fun sectorHashes(rows: Iterable<HashRow>): Map<String, Map<String, String>> {
        val concatenated = LinkedHashMap<String, LinkedHashMap<String, StringBuilder>>()
        rows.asSequence()
            .filter { it.entityName != SyncConstants.NOTE_REORDERING && it.entityId.isNotEmpty() }
            .sortedBy { it.entityId } // String order = UTF-16 code units, same as JavaScript's '<'
            .forEach { row ->
                concatenated
                    .getOrPut(row.entityName) { LinkedHashMap() }
                    .getOrPut(row.entityId.substring(0, 1)) { StringBuilder() }
                    .append(row.hash)
                    .append(if (row.isErased) '1' else '0')
            }
        return concatenated.mapValues { (_, sectors) -> sectors.mapValues { (_, text) -> sha1Base64(text.toString()) } }
    }

    /** Sectors that differ between [local] and [remote], in both directions. */
    public fun divergedSectors(
        local: Map<String, Map<String, String>>,
        remote: Map<String, Map<String, String>>,
    ): List<Pair<String, String>> {
        val diverged = mutableListOf<Pair<String, String>>()
        for (entityName in (local.keys + remote.keys)) {
            val mine = local[entityName].orEmpty()
            val theirs = remote[entityName].orEmpty()
            for (sector in (mine.keys + theirs.keys).sorted()) {
                if (mine[sector] != theirs[sector]) diverged += entityName to sector
            }
        }
        return diverged
    }
}
