package interloper.io.triliumgo.sync.protocol

import kotlinx.serialization.json.Json

/** JSON settings for the sync wire format. */
public val SyncJson: Json = Json {
    // Newer servers add fields; never fail on them.
    ignoreUnknownKeys = true
    // Trilium sends null for absent values; treat null as "use the default" where we have one.
    coerceInputValues = true
    // Send nulls explicitly so rows keep every column (the server rejects nothing, but rows must round-trip).
    explicitNulls = true
    encodeDefaults = true
}
