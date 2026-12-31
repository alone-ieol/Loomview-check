package com.loomview.app.util

import com.loomview.app.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for the string-based parts of [UrlPolicy] (no android.net.Uri needed). */
class UrlPolicyTest {

    private val doc =
        "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fwallpaper.html"

    @Test
    fun source_mustBeContentWithAuthority() {
        assertTrue(UrlPolicy.isAllowedSource("content", "com.android.providers.downloads.documents"))
        assertTrue(UrlPolicy.isAllowedSource("CONTENT", "provider"))

        assertFalse(UrlPolicy.isAllowedSource("https", "example.com"))
        assertFalse(UrlPolicy.isAllowedSource("http", "example.com"))
        assertFalse(UrlPolicy.isAllowedSource("file", ""))
        assertFalse(UrlPolicy.isAllowedSource("javascript", null))
        assertFalse(UrlPolicy.isAllowedSource("intent", "scan"))
        assertFalse(UrlPolicy.isAllowedSource("content", null))
        assertFalse(UrlPolicy.isAllowedSource("content", ""))
        assertFalse(UrlPolicy.isAllowedSource(null, "provider"))
    }

    @Test
    fun navigation_onlyToSelfOrAboutBlank() {
        assertTrue(UrlPolicy.isAllowedNavigation(doc, doc))
        assertTrue(UrlPolicy.isAllowedNavigation("$doc#section", doc))
        assertTrue(UrlPolicy.isAllowedNavigation("$doc?x=1", doc))
        assertTrue(UrlPolicy.isAllowedNavigation("about:blank", doc))
        assertTrue(UrlPolicy.isAllowedNavigation("about:srcdoc", doc))
        assertTrue(UrlPolicy.isAllowedNavigation("about:blank", null))

        assertFalse(UrlPolicy.isAllowedNavigation("https://example.com/", doc))
        assertFalse(UrlPolicy.isAllowedNavigation("file:///data/data/com.loomview.app/", doc))
        assertFalse(UrlPolicy.isAllowedNavigation("javascript:alert(1)", doc))
        assertFalse(UrlPolicy.isAllowedNavigation("content://other.provider/document/1", doc))
        // Nothing loaded yet -> nothing but about:blank is allowed.
        assertFalse(UrlPolicy.isAllowedNavigation(doc, null))
    }

    @Test
    fun navigation_toleratesEquivalentPercentEncoding() {
        val decoded = "content://com.android.externalstorage.documents/document/primary:Download/wallpaper.html"
        assertTrue(UrlPolicy.isAllowedNavigation(decoded, doc))
    }

    @Test
    fun subresource_localSchemesAlwaysAllowed_otherSchemesBlocked() {
        assertTrue(UrlPolicy.isAllowedSubresource("data:text/plain;base64,AAAA", doc))
        assertTrue(UrlPolicy.isAllowedSubresource("blob:null/0000", doc))
        assertTrue(UrlPolicy.isAllowedSubresource("about:blank", doc))

        assertFalse(UrlPolicy.isAllowedSubresource("file:///data/data/com.loomview.app/databases/loomview.db", doc))
        assertFalse(UrlPolicy.isAllowedSubresource("ftp://example.com/x", doc))
        assertFalse(UrlPolicy.isAllowedSubresource("intent://scan/#Intent;end", doc))
        assertFalse(UrlPolicy.isAllowedSubresource("javascript:alert(1)", doc))
        assertFalse(UrlPolicy.isAllowedSubresource("not a url", doc))
    }

    @Test
    fun subresource_contentOnlyForTheLoadedDocument() {
        assertTrue(UrlPolicy.isAllowedSubresource(doc, doc))
        assertFalse(UrlPolicy.isAllowedSubresource("content://other.provider/document/1", doc))
        assertFalse(UrlPolicy.isAllowedSubresource(doc, null))
    }

    @Test
    fun subresource_remoteFollowsBuildFlag() {
        // Defaults to false; only true when built with -Ploomview.allowRemoteContent=true.
        for (url in listOf("http://example.com/a.js", "https://example.com/a.js", "ws://example.com/", "wss://example.com/")) {
            assertEquals(BuildConfig.ALLOW_REMOTE_CONTENT, UrlPolicy.isAllowedSubresource(url, doc))
        }
    }

    @Test
    fun subresource_assetOriginAllowed_navigationBlocked() {
        val asset = "https://assets.loomview.local/model/haru.model3.json"
        assertTrue(UrlPolicy.isAllowedSubresource(asset, doc))
        assertTrue(UrlPolicy.isAllowedSubresource(asset, null))
        // Sub-resources only: top-level / POST navigation to it stays blocked.
        assertFalse(UrlPolicy.isAllowedNavigation(asset, doc))
        assertFalse(UrlPolicy.isAllowedMainFrameRequest(asset, doc))
        // Lookalike hosts are ordinary remote URLs.
        assertEquals(
            BuildConfig.ALLOW_REMOTE_CONTENT,
            UrlPolicy.isAllowedSubresource("https://assets.loomview.local.evil.com/a.png", doc),
        )
    }

    @Test
    fun mainFrameRequest_postNavigationTargetsBlocked() {
        // shouldOverrideUrlLoading is not called for POST, so the intercept layer must
        // refuse these main-frame targets itself. Remote stays blocked regardless of
        // ALLOW_REMOTE_CONTENT (that flag only relaxes sub-resources).
        assertFalse(UrlPolicy.isAllowedMainFrameRequest("https://example.com/submit", doc))
        assertFalse(UrlPolicy.isAllowedMainFrameRequest("http://10.0.2.2:8765/post-target", doc))
        assertFalse(UrlPolicy.isAllowedMainFrameRequest("content://other.provider/document/1", doc))
        assertFalse(UrlPolicy.isAllowedMainFrameRequest("file:///sdcard/other.html", doc))
        assertFalse(UrlPolicy.isAllowedMainFrameRequest("https://example.com/submit", null))
    }

    @Test
    fun mainFrameRequest_loadedDocumentAndAboutAllowed() {
        assertTrue(UrlPolicy.isAllowedMainFrameRequest(doc, doc))
        assertTrue(UrlPolicy.isAllowedMainFrameRequest("$doc?x=1#frag", doc))
        assertTrue(UrlPolicy.isAllowedMainFrameRequest("about:blank", doc))
    }

    @Test
    fun schemeOf_parsesAndRejects() {
        assertEquals("https", UrlPolicy.schemeOf("HTTPS://example.com"))
        assertEquals("content", UrlPolicy.schemeOf("content://a/b"))
        assertEquals("javascript", UrlPolicy.schemeOf("javascript:alert(1)"))
        assertNull(UrlPolicy.schemeOf("no-scheme-here"))
        assertNull(UrlPolicy.schemeOf(":oops"))
        assertNull(UrlPolicy.schemeOf("1http://x"))
        assertNull(UrlPolicy.schemeOf("ht tp://x"))
    }

    @Test
    fun normalize_survivesMalformedPercentEncoding() {
        // Must not throw; falls back to the raw string.
        assertEquals("content://a/b%zz", UrlPolicy.normalize("content://a/b%zz?q=1#f"))
    }
}
