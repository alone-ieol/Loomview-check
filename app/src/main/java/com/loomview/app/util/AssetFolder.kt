package com.loomview.app.util

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Opt-in asset folder serving for HTML documents (e.g. Live2D models).
 *
 * The user may link one SAF folder tree to one HTML document in the Viewer.
 * The page can then read files from that tree — and only that tree — via the
 * virtual origin https://assets.loomview.local/<relative path>. Nothing is
 * fetched from the network: shouldInterceptRequest answers these requests
 * locally, and release builds still hold no INTERNET permission.
 *
 * Security rules:
 *  - Only the exact host [HOST] over https is treated as an asset URL.
 *  - Path segments are percent-decoded once and rejected if they are ".",
 *    "..", empty, or contain '/', '\\' or NUL after decoding; a second
 *    decoding pass that would reveal a separator or dot segment (double
 *    encoding) is rejected too.
 *  - Only allowlisted extensions are served (no html/js/css/executables).
 *  - Lookup walks the tree segment by segment matching display names via
 *    DocumentsContract; no URI is ever built by string concatenation from
 *    page-supplied input, so the page cannot name anything outside the tree.
 *  - Not linked, not found, permission lost, or any provider error all
 *    answer 404 instead of crashing or falling through to the network.
 */
object AssetOrigin {

    const val HOST = "assets.loomview.local"

    private const val PREFIX = "https://$HOST"

    /** Extension (lowercase, no dot) to MIME type. Deliberately conservative. */
    internal val MIME_BY_EXTENSION: Map<String, String> = mapOf(
        "json" to "application/json", // includes .model3.json/.motion3.json/.physics3.json/.exp3.json
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "moc3" to "application/octet-stream",
        "wav" to "audio/wav",
        "mp3" to "audio/mpeg",
        "ogg" to "audio/ogg",
        "txt" to "text/plain",
    )

    /** True only for https URLs on the exact virtual host (no port, no userinfo, no subdomain). */
    fun isAssetUrl(url: String): Boolean {
        if (!url.regionMatches(0, PREFIX, 0, PREFIX.length, ignoreCase = true)) return false
        val rest = url.substring(PREFIX.length)
        return rest.isEmpty() || rest[0] == '/' || rest[0] == '?' || rest[0] == '#'
    }

    /**
     * Decoded, validated path segments for an asset URL, or null if the URL is
     * not an asset URL, has no path, traverses, or ends in a non-allowlisted
     * extension. Pure JVM so it is unit-testable.
     */
    fun parseAssetPath(url: String): List<String>? {
        if (!isAssetUrl(url)) return null
        var path = url.substring(PREFIX.length)
        val cut = path.indexOfAny(charArrayOf('?', '#'))
        if (cut >= 0) path = path.substring(0, cut)
        if (!path.startsWith("/") || path.length == 1) return null

        val segments = mutableListOf<String>()
        for (raw in path.substring(1).split('/')) {
            if (raw.isEmpty()) return null // "//" or trailing slash
            val decoded = percentDecode(raw) ?: return null
            if (!isSafeSegment(decoded)) return null
            // Double-encoded traversal: "%252e%252e" decodes once to "%2e%2e",
            // which must not be handed to a provider that might decode again.
            val second = percentDecode(decoded)
            if (second != null && second != decoded && !isSafeSegment(second)) return null
            segments.add(decoded)
        }
        if (mimeTypeFor(segments.last()) == null) return null
        return segments
    }

    private fun isSafeSegment(segment: String): Boolean =
        segment.isNotEmpty() &&
            segment != "." &&
            segment != ".." &&
            segment.none { it == '/' || it == '\\' || it == '\u0000' }

    /** MIME type for an allowlisted file name, or null. Pure JVM. */
    fun mimeTypeFor(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return null
        return MIME_BY_EXTENSION[fileName.substring(dot + 1).lowercase()]
    }
}

/** Serves asset URLs from a user-linked SAF tree; every failure is a 404. */
object AssetFolderServer {

    fun serve(resolver: ContentResolver, treeUri: Uri?, url: String): WebResourceResponse {
        val segments = AssetOrigin.parseAssetPath(url) ?: return notFound()
        if (treeUri == null) return notFound()
        return try {
            serveUnsafe(resolver, treeUri, segments) ?: notFound()
        } catch (_: Exception) {
            // Permission revoked, provider gone, malformed tree URI, ...
            notFound()
        }
    }

    private fun serveUnsafe(
        resolver: ContentResolver,
        treeUri: Uri,
        segments: List<String>,
    ): WebResourceResponse? {
        var documentId = DocumentsContract.getTreeDocumentId(treeUri)
        for ((index, segment) in segments.withIndex()) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            var foundId: String? = null
            var foundMime: String? = null
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == segment) {
                        foundId = cursor.getString(0)
                        foundMime = cursor.getString(2)
                        break
                    }
                }
            }
            val id = foundId ?: return null
            val isLast = index == segments.lastIndex
            if (isLast) {
                if (foundMime == DocumentsContract.Document.MIME_TYPE_DIR) return null
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                val stream = resolver.openInputStream(documentUri) ?: return null
                val mime = AssetOrigin.mimeTypeFor(segment) ?: return null
                val encoding = if (mime == "application/json" || mime == "text/plain") "utf-8" else null
                return WebResourceResponse(
                    mime,
                    encoding,
                    200,
                    "OK",
                    // The page origin is content:// (opaque), so fetch/WebGL
                    // texture loads are cross-origin and need this header.
                    // It only ever exposes the tree the user linked.
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    stream,
                )
            }
            if (foundMime != DocumentsContract.Document.MIME_TYPE_DIR) return null
            documentId = id
        }
        return null
    }

    private fun notFound(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        404,
        "Not Found",
        mapOf("Access-Control-Allow-Origin" to "*"),
        ByteArrayInputStream(ByteArray(0)),
    )
}
