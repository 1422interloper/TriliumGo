package interloper.io.triliumgo.sync.auth

import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Credentials for the sync seed and login steps. See docs/sync-protocol.md sections 2 and 3. */
public object SyncAuth {
    private val timestampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    /** Current UTC time as Trilium writes it, e.g. `2026-12-10 01:02:03.456Z`. */
    public fun utcTimestamp(clock: Clock = Clock.systemUTC()): String = timestampFormat.format(clock.instant())

    /** Base64 HMAC-SHA256 of [timestamp], keyed with the document secret's bytes. */
    public fun loginHash(documentSecret: String, timestamp: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(documentSecret.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        return mac.doFinal(timestamp.toByteArray(Charsets.UTF_8)).toByteString().base64()
    }

    /** Value of the `trilium-cred` header for the sync seed request. */
    public fun credentialHeader(password: String): String =
        "dummy:$password".encodeUtf8().base64()
}
