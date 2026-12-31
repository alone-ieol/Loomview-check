package com.loomview.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for the virtual asset origin path rules. */
class AssetOriginTest {

    @Test
    fun assetUrl_exactHostHttpsOnly() {
        assertTrue(AssetOrigin.isAssetUrl("https://assets.loomview.local/model/haru.model3.json"))
        assertTrue(AssetOrigin.isAssetUrl("HTTPS://ASSETS.LOOMVIEW.LOCAL/a.png"))

        assertFalse(AssetOrigin.isAssetUrl("http://assets.loomview.local/a.png"))
        assertFalse(AssetOrigin.isAssetUrl("https://sub.assets.loomview.local/a.png"))
        assertFalse(AssetOrigin.isAssetUrl("https://assets.loomview.local.evil.com/a.png"))
        assertFalse(AssetOrigin.isAssetUrl("https://assets.loomview.local:443/a.png"))
        assertFalse(AssetOrigin.isAssetUrl("https://user@assets.loomview.local/a.png"))
        assertFalse(AssetOrigin.isAssetUrl("https://example.com/a.png"))
    }

    @Test
    fun parseAssetPath_acceptsModelPaths() {
        assertEquals(
            listOf("model", "haru.model3.json"),
            AssetOrigin.parseAssetPath("https://assets.loomview.local/model/haru.model3.json"),
        )
        assertEquals(
            listOf("motions", "idle.motion3.json"),
            AssetOrigin.parseAssetPath("https://assets.loomview.local/motions/idle.motion3.json?v=1#x"),
        )
        assertEquals(
            listOf("tex 01.png"),
            AssetOrigin.parseAssetPath("https://assets.loomview.local/tex%2001.png"),
        )
        assertEquals(
            listOf("haru.moc3"),
            AssetOrigin.parseAssetPath("https://assets.loomview.local/haru.moc3"),
        )
    }

    @Test
    fun parseAssetPath_rejectsTraversal() {
        for (url in listOf(
            "https://assets.loomview.local/../secret.json",
            "https://assets.loomview.local/model/../../secret.json",
            "https://assets.loomview.local/%2e%2e/secret.json",
            "https://assets.loomview.local/%2E%2E%2Fsecret.json",
            "https://assets.loomview.local/model/%2e%2e%2fsecret.json",
            "https://assets.loomview.local/%252e%252e/secret.json",
            "https://assets.loomview.local/model/%252e%252e%252fsecret.json",
            "https://assets.loomview.local/./a.png",
            "https://assets.loomview.local//a.png",
            "https://assets.loomview.local/model//a.png",
            "https://assets.loomview.local/model/",
            "https://assets.loomview.local/",
            "https://assets.loomview.local",
            "https://assets.loomview.local/model\\a.png",
            "https://assets.loomview.local/model%5ca.png",
            "https://assets.loomview.local/a%00.png",
            "https://assets.loomview.local/%zz.png",
        )) {
            assertNull(url, AssetOrigin.parseAssetPath(url))
        }
    }

    @Test
    fun parseAssetPath_extensionAllowlist() {
        for (name in listOf("a.json", "a.png", "a.jpg", "a.jpeg", "a.webp", "a.gif",
            "a.moc3", "a.wav", "a.mp3", "a.ogg", "a.txt", "a.PNG")) {
            assertEquals(name, listOf(name), AssetOrigin.parseAssetPath("https://assets.loomview.local/$name"))
        }
        for (name in listOf("a.html", "a.htm", "a.js", "a.css", "a.exe", "a.bin",
            "a.zip", "a", ".json", "a.", "a.json.exe")) {
            assertNull(name, AssetOrigin.parseAssetPath("https://assets.loomview.local/$name"))
        }
    }

    @Test
    fun mimeTypeFor_allowlistedOnly() {
        assertEquals("application/json", AssetOrigin.mimeTypeFor("haru.physics3.json"))
        assertEquals("image/png", AssetOrigin.mimeTypeFor("texture_00.PNG"))
        assertEquals("application/octet-stream", AssetOrigin.mimeTypeFor("haru.moc3"))
        assertNull(AssetOrigin.mimeTypeFor("evil.js"))
        assertNull(AssetOrigin.mimeTypeFor("noextension"))
    }
}
