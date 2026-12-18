package app.recordly.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which non-loopback URLs may open in the external browser from the WebView.
 * Everything else is blocked while the WebView stays on the loopback origin.
 */
class ExternalUrlPolicyTest {

    @Test
    fun httpAndHttpsMainFrame_openExternally() {
        assertTrue(ExternalUrlPolicy.shouldOpenExternally("https", "recordly.app", true))
        assertTrue(ExternalUrlPolicy.shouldOpenExternally("http", "example.com", true))
        assertTrue(ExternalUrlPolicy.shouldOpenExternally("HTTPS", "example.com", true))
    }

    @Test
    fun subframeNavigations_neverOpenExternally() {
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("https", "example.com", false))
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("mailto", null, false))
    }

    @Test
    fun loopbackHosts_neverOpenExternally() {
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("http", "127.0.0.1", true))
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("https", "localhost", true))
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("http", "LOCALHOST", true))
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("http", "::1", true))
    }

    @Test
    fun mailto_opensExternally() {
        assertTrue(ExternalUrlPolicy.shouldOpenExternally("mailto", null, true))
        assertTrue(
            ExternalUrlPolicy.shouldOpenExternally(
                "mailto",
                "neerubhavidittomao@gmail.com",
                true,
            ),
        )
    }

    @Test
    fun dangerousSchemes_areBlocked() {
        for (scheme in listOf("intent", "javascript", "file", "data", "content", "ftp", null, "")) {
            assertFalse(
                "scheme=$scheme",
                ExternalUrlPolicy.shouldOpenExternally(scheme, "example.com", true),
            )
        }
    }

    @Test
    fun httpWithoutHost_isBlocked() {
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("https", null, true))
        assertFalse(ExternalUrlPolicy.shouldOpenExternally("https", "  ", true))
    }

    @Test
    fun loopbackHostDetection() {
        assertTrue(ExternalUrlPolicy.isLoopbackHost("127.0.0.1"))
        assertTrue(ExternalUrlPolicy.isLoopbackHost("localhost"))
        assertTrue(ExternalUrlPolicy.isLoopbackHost("[::1]"))
        assertFalse(ExternalUrlPolicy.isLoopbackHost("127.0.0.1.evil.example"))
        assertFalse(ExternalUrlPolicy.isLoopbackHost("example.com"))
        assertFalse(ExternalUrlPolicy.isLoopbackHost(null))
    }

    @Test
    fun safeExternalSchemes() {
        assertTrue(ExternalUrlPolicy.isSafeExternalScheme("http"))
        assertTrue(ExternalUrlPolicy.isSafeExternalScheme("https"))
        assertTrue(ExternalUrlPolicy.isSafeExternalScheme("mailto"))
        assertTrue(ExternalUrlPolicy.isSafeExternalScheme("Https"))
        assertFalse(ExternalUrlPolicy.isSafeExternalScheme("intent"))
        assertFalse(ExternalUrlPolicy.isSafeExternalScheme(null))
    }
}
