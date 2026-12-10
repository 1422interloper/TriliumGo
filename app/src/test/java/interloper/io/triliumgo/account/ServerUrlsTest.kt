package interloper.io.triliumgo.account

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlsTest {
    @Test
    fun `https is assumed and the path always ends in a slash`() {
        assertEquals("https://notes.example.com/", ServerUrls.normalize("notes.example.com").toString())
        assertEquals("https://example.com/trilium/", ServerUrls.normalize("  example.com/trilium ").toString())
        assertEquals("http://192.168.1.5:8080/", ServerUrls.normalize("http://192.168.1.5:8080").toString())
        assertEquals("https://example.com/trilium/", ServerUrls.normalize("https://example.com/trilium/?x=1#top").toString())
    }

    @Test
    fun `nonsense is rejected`() {
        assertNull(ServerUrls.normalize(""))
        assertNull(ServerUrls.normalize("   "))
        assertNull(ServerUrls.normalize("ftp://example.com"))
        assertNull(ServerUrls.normalize("http://"))
    }

    @Test
    fun `plain http is only flagged off the local network`() {
        assertTrue(ServerUrls.isInsecure("http://notes.example.com/".toHttpUrl()))
        assertFalse(ServerUrls.isInsecure("https://notes.example.com/".toHttpUrl()))
        assertFalse(ServerUrls.isInsecure("http://192.168.1.5:8080/".toHttpUrl()))
        assertFalse(ServerUrls.isInsecure("http://10.0.0.2/".toHttpUrl()))
        assertFalse(ServerUrls.isInsecure("http://172.20.0.1/".toHttpUrl()))
        assertTrue(ServerUrls.isInsecure("http://172.40.0.1/".toHttpUrl()))
        assertFalse(ServerUrls.isInsecure("http://trilium.local/".toHttpUrl()))
    }
}
