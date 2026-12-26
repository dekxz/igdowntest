package com.igdownloader.app

/**
 * Decides whether a history line is the same download as the one being requested.
 * Posts are compared by shortcode (or story id), so "www.", "?igsh=", /p/ vs /reel/ etc. don't matter.
 */
object HistoryMatch {

    private val POST = Regex("""instagram\.com/(?:(?!share/)[A-Za-z0-9._]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""")
    private val STORY = Regex("""instagram\.com/stories/[A-Za-z0-9._]+/(\d+)""")
    private val OTHER_FORMATS = setOf("gif", "mp3", "image")

    /** Shortcodes are case sensitive, so they are compared exactly. */
    private fun postId(text: String): String? =
        POST.find(text)?.let { "post:" + it.groupValues[1] }
            ?: STORY.find(text)?.let { "story:" + it.groupValues[1] }

    /** Same format, or two video qualities where either one is "best". */
    private fun sameFormat(logged: String, wanted: String): Boolean {
        val a = logged.lowercase()
        val b = wanted.lowercase()
        if (a == b) return true
        if (a in OTHER_FORMATS || b in OTHER_FORMATS) return false
        return a == "best" || b == "best"
    }

    fun matches(line: String, url: String, identifier: String): Boolean {
        val entry = line.trim().removePrefix("\uFEFF")
        val hasFormat = '|' in entry
        val loggedUrl = entry.substringBeforeLast('|').trim()
        val id = postId(url)
        val samePost = if (id != null) postId(loggedUrl) == id else loggedUrl == url.trim()
        if (!samePost) return false
        // a bare URL with no format counts as downloaded
        return !hasFormat || sameFormat(entry.substringAfterLast('|').trim(), identifier)
    }
}
