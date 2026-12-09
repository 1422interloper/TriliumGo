package interloper.io.triliumgo.sync

/** Protocol constants. See docs/sync-protocol.md for where each one comes from. */
public object SyncConstants {
    /** Sync protocol versions Trilium Go has been tested against. 41 = Trilium 0.107 and 0.108. */
    public val TESTED_SYNC_VERSIONS: Set<Int> = setOf(41)

    /** Request bodies longer than this many UTF-16 characters are sent as several pages. */
    public const val PAGE_SIZE: Int = 1_000_000

    /** Maximum entity changes pushed in one request. */
    public const val PUSH_BATCH_SIZE: Int = 1000

    /** Give up re-syncing one diverged sector after this many attempts in one run. */
    public const val MAX_SECTOR_ATTEMPTS: Int = 3

    /** Give up a sync run that still hasn't converged after this many rounds. */
    public const val MAX_ROUNDS: Int = 50

    /** Mixed into protected content before hashing so its blobId differs from the same plaintext unprotected. */
    public const val PROTECTED_BLOB_PREFIX: String = "t\$[nvQg7q)&_ENCRYPTED_?M:Bf&j3jr_"

    /** blobId of empty content. */
    public const val EMPTY_BLOB_ID: String = "z4PhNX7vuL3xVChQ1m2A"

    /** Pseudo-entity that carries a parent's child order; never part of the integrity check. */
    public const val NOTE_REORDERING: String = "note_reordering"

    /** componentId used when a change didn't come from a specific UI component. */
    public const val NO_COMPONENT: String = "NA"
}

/** Whether a server's sync version is one we've tested. */
public sealed interface SyncVersionSupport {
    public val serverVersion: Int

    public data class Tested(override val serverVersion: Int) : SyncVersionSupport

    /** Not tested: the app should warn and only continue if the user opts in. */
    public data class Untested(override val serverVersion: Int) : SyncVersionSupport

    public companion object {
        public fun of(serverVersion: Int): SyncVersionSupport =
            if (serverVersion in SyncConstants.TESTED_SYNC_VERSIONS) Tested(serverVersion) else Untested(serverVersion)
    }
}
