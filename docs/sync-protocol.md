# Trilium sync protocol: implementation notes

How Trilium Go speaks Trilium's desktop sync protocol. These are our own notes, written from
observing the protocol of **Trilium v0.108.0 (sync version 41)**. Trilium's own developer page
"Synchronisation" is out of date (it describes endpoints that no longer exist). Where it disagrees
with this file, this file wins until a real server proves otherwise.

Trilium is AGPL-3.0. Trilium Go's sync code is written from these notes, not ported from Trilium or
from other clients.

Items marked **[verify]** have not yet been confirmed against a live server.

## 1. Versions

- The server reports `syncVersion` from `GET /api/setup/status` and `GET /api/app-info`.
- The login request must carry exactly the server's sync version, or the server answers 400.
- Trilium Go keeps a list of versions it has been **tested** against (`TESTED_SYNC_VERSIONS`).
  An untested version is not refused outright: the app warns and lets the user opt in, then sends
  the server's own version number.

## 2. Setup (once per device)

`GET /api/setup/sync-seed`

| Header | Value |
|---|---|
| `trilium-cred` | base64 of the UTF-8 string `dummy:<password>` (the user name is ignored) |
| `trilium-totp` | the 6-digit code, only when two-factor login is on |

The answer is `{ "options": [ {name, value, ...}, ... ], "syncVersion": 41 }`. The two options that
matter are `documentId` and `documentSecret`. The secret is the device's long-term credential: it
goes into the Android Keystore, and the password is discarded.

Failures are 401 with a plain-text body: `Incorrect password`, `TOTP token is required`,
`Incorrect TOTP token`. A server that hasn't been set up answers 400.

## 3. Login (every sync run)

`POST /api/login/sync` with JSON `{ "timestamp", "syncVersion", "hash" }`

- `timestamp`: current UTC time formatted `yyyy-MM-dd HH:mm:ss.SSS'Z'` (a space, not `T`). It has
  to be within 5 minutes of the server's clock.
- `hash`: base64 of HMAC-SHA256, where the key is the bytes of `documentSecret` and the message is
  the timestamp string.
- Success: `{ "instanceId", "maxEntityChangeId" }` and a session cookie (`trilium.sid`), which every
  `/api/sync/*` call then sends.
- Errors (JSON `{message}`): 401 for clock skew, 400 for a sync-version mismatch, 400 when the
  credentials belong to a different document.

If our `lastSyncedPull` is higher than `maxEntityChangeId`, lower it to that value.

## 4. Entity changes

Every change to a synced row is described by an *entity change*:

| Field | Meaning |
|---|---|
| `id` | the sender's local autoincrement id (receivers ignore it) |
| `entityName` | table: `notes`, `branches`, `attributes`, `revisions`, `attachments`, `blobs`, `options`, `etapi_tokens`, or the pseudo-entity `note_reordering` |
| `entityId` | primary key of the row (for `note_reordering`, the parent note id) |
| `hash` | fingerprint of the row (section 7) |
| `isErased` | the row was erased for good; no row is sent |
| `utcDateChanged` | when it changed; drives conflict resolution |
| `isSynced` | false only for device-local options (never sent) |
| `componentId` | UI component that made the change; `"NA"` when unknown |
| `changeId` | 12 random characters, unique per change; receivers skip a `changeId` they already have |
| `instanceId` | the instance that made the change |

Booleans arrive as either `true`/`false` or `1`/`0`. The wire format pairs a change with its row as
`{ "entityChange": {...}, "entity": {...} | absent }`.

The `entity` is the database row as a JSON object, using SQLite's column names and values (booleans
as 0/1). For `blobs` the `content` is base64 of the raw bytes. For `note_reordering` the entity is a
map of `branchId` to `notePosition`.

Soft deletion (`isDeleted = 1`) travels inside the row like any other change. Erasure has
`isErased = true` and no row.

## 5. Pull

`GET /api/sync/changed?instanceId=<ours>&lastEntityChangeId=<cursor>&logMarkerId=<random>[&maxBlobContentSize=<bytes>]`

Answer: `{ "entityChanges": [record...], "lastEntityChangeId", "outstandingPullCount" }`

- The server leaves out changes stamped with our `instanceId`.
- Each response is capped at about 8 MB.
- Always advance the cursor to `lastEntityChangeId`, **even when `entityChanges` is empty**: the server
  may have skipped past a run of our own changes.
- Stop when a response is empty and the cursor didn't move, or when `outstandingPullCount` is 0.
- With `maxBlobContentSize`, oversized blobs arrive with empty `content` but their real hash (a
  "stub"). The blob's `blobId` then won't match the hash of empty content, which is how a stub is
  recognised; fetch its content later, when the file is opened.

**How Trilium itself applies a pulled change** (we do the same, plus section 9):

1. Skip it if we already hold its `changeId`.
2. Compare with our own entity change for the same `(entityName, entityId)`. If ours is missing, or
   ours is the same age or older (string comparison of `utcDateChanged`), take the remote one. A
   remote time in the future is treated as now; a local time in the future always loses.
3. If ours is newer and differs, keep ours and queue it to be sent again.
4. Store the remote entity change exactly as received (hash included) with the sender's
   `instanceId`. Hashes are never recomputed on receipt.

## 6. Push

`PUT /api/sync/update?logMarkerId=<random>` with JSON `{ "entities": [record...], "instanceId": <ours> }`

- Send our entity changes with local id greater than `lastSyncedPush`, in batches of at most 1000.
- Leave out changes stamped with the **server's** instance id (they came from the server), but move
  the cursor past them.
- Stamp each record's `entityChange` with our `instanceId`, a fresh `changeId` for new changes, and
  `componentId` (`"NA"` if none).
- A body longer than 1,000,000 characters is split into pages. Each page is sent with headers
  `pageCount`, `pageIndex` (from 0) and `requestId` (the same random id for every page), with
  `Content-Type: text/plain`; the server joins the pages and parses the result. Single-page bodies
  use `pageCount: 1` and `application/json`.
- Our splitter never cuts between the two halves of a UTF-16 surrogate pair.
- The server applies the whole batch in one transaction and returns an empty body.

## 7. Fingerprints (hashes)

`sha1b64(s)` = base64 of SHA-1 over the UTF-8 bytes of `s` after **NFC normalisation**.

**Entity hash** = first 10 characters of `sha1b64("|" + f1 + "|" + f2 ... [+ "|deleted"])`. Each field
is written the way JavaScript turns a value into text:

| Entity | Fields in order |
|---|---|
| notes | noteId, title, isProtected*, type, mime, blobId |
| branches | branchId, noteId, parentNoteId, prefix |
| attributes | attributeId, noteId, type, name, value†, isInheritable* |
| revisions | revisionId, noteId, title, description†, source‡, isProtected*, dateLastEdited, dateCreated, utcDateLastEdited, utcDateCreated, utcDateModified, blobId |
| attachments | attachmentId, ownerId, role, mime, title, blobId, utcDateScheduledForErasureSince |
| options | name, value |
| etapi_tokens | etapiTokenId, name, tokenHash, utcDateCreated, utcDateModified, isDeleted* |

- \* written as `true` / `false` (from the 0/1 column)
- † empty string when null
- ‡ `auto` when null or empty
- any other null is written `null`
- `|deleted` is appended when the row's `isDeleted` is set
- **[verify]** for protected notes, whether the title is hashed encrypted (as stored) or decrypted

**Blob hash** (not truncated) = `sha1b64(blobId + "|" + content + ["|" + textRepresentation])`.
`content` is the stored bytes decoded as UTF-8. The `textRepresentation` part is only added when it
is non-empty. **[verify]** that binary content (lossy UTF-8 decoding) matches the server byte for byte.

**blobId** = first 15 bytes of SHA-512 over the content, base64 (20 characters), with `+` replaced by
`X` and `/` by `Y`.

- The SHA-512 is computed over the *plaintext*. For protected content, the plaintext is first
  prefixed with the constant `t$[nvQg7q)&_ENCRYPTED_?M:Bf&j3jr_`.
- Empty content gives `z4PhNX7vuL3xVChQ1m2A` (Trilium's `EMPTY_BLOB_ID`; our test checks it).

**New ids** (notes, branches, attributes, `changeId`, `instanceId`): 12 random characters from
`0-9A-Za-z`.

## 8. Integrity check

After `POST /api/sync/finished`, call `GET /api/sync/check`. The answer is
`{ "entityHashes": { entityName: { sector: hash } }, "maxEntityChangeId" }`.

- Skip the check if our pull cursor is below `maxEntityChangeId`, or if we have unsent changes.
- **Sector hash:** take all synced entity changes except `note_reordering` and sort them by
  `entityId`. Group them by `entityName`, then by sector (the first character of `entityId`). For each
  group, concatenate `hash + ("1" if erased else "0")` over its rows and apply `sha1b64`.
- Compare both directions. A sector present on only one side counts as different.
- For each different sector:
  1. `POST /api/sync/check-entity-changes` (once per round)
  2. `POST /api/sync/queue-sector/<entityName>/<sector>`
  3. re-queue that sector locally too
  4. run another round
- Give up on a sector after 3 attempts, and on the run after 50 rounds.

## 9. Trilium Go additions

- **Conflict parking:** before applying a pulled change, check whether we hold an *unsent* local
  change to the same entity. If so, park the remote version for the conflict screen instead of
  letting the newest timestamp win silently.
- **Rows kept verbatim:** synced rows are stored exactly as received, and only the fields we query
  are indexed. A new server column then travels back unchanged instead of breaking the app.

## 10. Sync loop

Repeat until there's nothing left to do (at most 50 rounds):

login → push → pull → push → finished → integrity check

Run it every 60 s while the app is open, and from WorkManager in the background.

## Open questions

- [verify] Protected-note title hashing (section 7).
- [verify] Hashing of binary blob content.
- [verify] Whether `/api/sync/*` needs any header besides the session cookie (no CSRF token expected).
- Encryption details for protected notes are left for the protected-session work.
