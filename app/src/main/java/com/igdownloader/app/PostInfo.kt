package com.igdownloader.app

import org.json.JSONObject

/** One photo or video of a post, read from yt-dlp's JSON output (-J). */
data class PostEntry(
    /** 1-based position, as used by --playlist-items. */
    val index: Int,
    val title: String,
    val isVideo: Boolean,
    val imageUrl: String?,
    val username: String,
    val caption: String,
    val shortcode: String,
)

object PostInfo {
    fun parse(output: String): List<PostEntry> {
        val json = output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") }
            ?: return emptyList()
        val root = JSONObject(json)
        val entries = root.optJSONArray("entries")
        val nodes = if (entries != null) {
            (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
        } else {
            listOf(root)
        }
        return nodes.mapIndexed { i, n ->
            val isVideo = (n.optJSONArray("formats")?.length() ?: 0) > 0 || n.has("url")
            // yt-dlp lists thumbnails from smallest to largest
            val thumbs = n.optJSONArray("thumbnails")
            val image = thumbs?.optJSONObject(thumbs.length() - 1)?.text("url") ?: n.text("thumbnail")
            val username = n.text("channel") ?: root.text("channel") ?: "instagram"
            PostEntry(
                index = i + 1,
                title = n.text("title") ?: "${if (isVideo) "Video" else "Photo"} by $username",
                isVideo = isVideo,
                imageUrl = image,
                username = username,
                caption = n.text("description") ?: root.text("description") ?: "",
                shortcode = n.text("id") ?: "post",
            )
        }
    }

    /** A string field, or null if it is missing, JSON null or empty. */
    private fun JSONObject.text(key: String): String? =
        if (isNull(key)) null else optString(key).ifEmpty { null }
}
