package interloper.io.triliumgo.sync.auth

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class SyncAuthTest {
    @Test
    fun `timestamp uses a space, milliseconds and Z`() {
        val clock = Clock.fixed(Instant.parse("2026-12-10T01:02:03.456Z"), ZoneOffset.ofHours(10))
        assertEquals("2026-12-10 01:02:03.456Z", SyncAuth.utcTimestamp(clock))
    }

    @Test
    fun `login hash matches an independent HMAC-SHA256`() {
        // Computed with Node: createHmac("sha256", Buffer.from(secret, "ascii")).update(ts).digest("base64")
        assertEquals(
            "i/irWWN1nZLW5/lexf8f9QhDhbr3Y61h4mtdW5o8ut8=",
            SyncAuth.loginHash("aBcD1234secretXYZ", "2026-12-10 01:02:03.456Z"),
        )
    }

    @Test
    fun `credential header is base64 of dummy colon password`() {
        val header = SyncAuth.credentialHeader("pä:ss")
        assertEquals("dummy:pä:ss", String(Base64.getDecoder().decode(header), Charsets.UTF_8))
    }
}
