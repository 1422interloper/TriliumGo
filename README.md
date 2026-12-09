# Trilium Go

Trilium Go is an unofficial Android client for [Trilium Notes](https://github.com/TriliumNext/Trilium), written in Kotlin with Jetpack Compose. It is not affiliated with the Trilium project or TriliumNext.

The app joins your Trilium server the same way the desktop app does, through Trilium's sync protocol. Your phone keeps a full copy of the notes, so you can read and edit them offline, and changes sync back when you're connected again. Trilium's REST API (ETAPI) can't push changes to clients or open protected notes, which is why it's only used as a helper for a few online-only features.

## Status

Early. The sync layer and the local database work against a real Trilium server and have tests. The app itself is still a shell: there are no note screens yet, and protected notes can't be opened yet.

| Part | State |
|---|---|
| Sync protocol (`core/sync`) | Done and tested against Trilium v0.108.0 |
| Local database (`core/data`) | Done: Room store that passes the same tests as the sync layer's reference store |
| Protected notes | Planned |
| Note screens | Planned |

Trilium Go is tested with Trilium v0.108.0, which uses sync version 41. If your server reports a different sync version, the app will warn you and let you decide whether to try it.

## Layout

```
app/                  Android app
core/sync/            Sync protocol, plain Kotlin with no Android dependencies
core/data/            Local database (Room): synced rows, change log, conflicts
docs/sync-protocol.md How the protocol works, as we understand it
scripts/trilium-it.sh Runs the sync tests against a throwaway Trilium server
```

Trilium's own developer page on sync is out of date, so `docs/sync-protocol.md` documents the protocol from scratch. It covers login, pulling and pushing changes, the hash formats and the integrity check, and it lists the details that still need checking.

## Building

You need a recent Android Studio (the project uses AGP 9.5) and JDK 17 or newer. The app runs on Android 7.0 (API 24) and up.

```sh
./gradlew :app:assembleDebug
```

## Tests

The unit tests run on the JVM in a few seconds, with no device or emulator (the database tests use Robolectric):

```sh
./gradlew :core:sync:test :core:data:testDebugUnitTest
```

Both stores, the in-memory reference store in `core/sync` and the Room store in `core/data`, run the same shared tests from `core/sync/src/testFixtures`. A behaviour change goes into the reference store and the contract first, and the Room store has to follow.

To test against a real server, install Podman or Docker and run:

```sh
scripts/trilium-it.sh
```

The script starts a disposable `triliumnext/trilium` container, creates an empty document with a password, and runs the tests against it, once with each store. The server tests fill it with awkward content (accented and emoji titles, a binary file, attachments, revisions, a deleted note), sync it to the phone side, and recompute every hash the server made. They also push a note from the phone side and edit the same note on both sides to check that the conflict is held for the user. The container is removed at the end.

```sh
TRILIUM_VERSION=v0.107.0 scripts/trilium-it.sh   # another server version
KEEP=1 scripts/trilium-it.sh                     # leave the server running afterwards
IT_ONLY=1 scripts/trilium-it.sh                  # only the real-server tests
```

## License

Trilium Go is licensed under the [GNU Affero General Public License v3.0 or later](LICENSE).

We worked out the protocol details by reading Trilium's source code, which is also AGPL-3.0. Using the same license keeps the two projects compatible and means nobody has to wonder whether the sync code counts as derived from Trilium's.
