package mon.launcher.core

import org.json.JSONObject

/** The newest MonLauncher release on GitHub. */
data class Release(
    /** "0.2.0-beta.2", from the tag without its "v". */
    val version: String,
    val notes: String,
    val apkUrl: String,
    val apkSize: Long,
)

object Updates {
    const val LATEST_URL = "https://api.github.com/repos/monfbull/MonLauncher/releases/latest"
    /** The asset every release attaches. */
    const val APK_NAME = "MonLauncher.apk"
    /** Home checks this often while it's showing. */
    const val CHECK_EVERY_MS = 24 * 60 * 60_000L
    /** After a failed check, try again this much later. */
    const val RETRY_AFTER_MS = 60 * 60_000L
    /** Opening Settings checks again, but not more often than this. */
    const val SETTINGS_CHECK_AFTER_MS = 5 * 60_000L

    /** A check from the future means the clock was changed, so it doesn't count. */
    fun needsCheck(lastCheck: Long, now: Long, every: Long = CHECK_EVERY_MS): Boolean =
        now - lastCheck >= every || lastCheck > now

    /**
     * Null when the release has no APK attached. GitHub's "latest" already leaves out drafts and pre-releases.
     * [allowHttp] is only for test builds that read a feed from a computer on the network.
     */
    fun parseLatest(json: String, allowHttp: Boolean = false): Release? {
        val root = JSONObject(json)
        val assets = root.optJSONArray("assets") ?: return null
        val apk = (0 until assets.length()).map(assets::getJSONObject).firstOrNull { it.optString("name") == APK_NAME } ?: return null
        val url = apk.optString("browser_download_url")
        if (!url.startsWith("https://") && !(allowHttp && url.startsWith("http://"))) return null
        return Release(
            version = root.getString("tag_name").removePrefix("v"),
            notes = root.optString("body"),
            apkUrl = url,
            apkSize = apk.optLong("size"),
        )
    }

    /** True when [release] is newer than the running [installed] version name. */
    fun isNewer(release: Release, installed: String): Boolean = compareVersions(release.version, installed) > 0

    /**
     * Compares "1.2.3-beta.4" style versions by semantic versioning rules: a release is newer than its
     * betas, and beta.10 is newer than beta.9. A "-dev" ending counts as the version it builds towards,
     * so a dev build isn't offered its own release. Unreadable versions are never newer.
     */
    fun compareVersions(a: String, b: String): Int {
        val left = Version.parse(a) ?: return -1
        val right = Version.parse(b) ?: return 1
        return left.compareTo(right)
    }

    private class Version(val numbers: List<Int>, val pre: List<String>) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
                val c = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            // No pre-release part means the full release, which is newer.
            if (pre.isEmpty() || other.pre.isEmpty()) return other.pre.size.coerceAtMost(1) - pre.size.coerceAtMost(1)
            for (i in 0 until minOf(pre.size, other.pre.size)) {
                val c = comparePart(pre[i], other.pre[i])
                if (c != 0) return c
            }
            return pre.size.compareTo(other.pre.size)
        }

        private fun comparePart(a: String, b: String): Int {
            val x = a.toIntOrNull()
            val y = b.toIntOrNull()
            return when {
                x != null && y != null -> x.compareTo(y)
                x != null -> -1
                y != null -> 1
                else -> a.compareTo(b)
            }
        }

        companion object {
            fun parse(text: String): Version? {
                val clean = text.trim().removePrefix("v").removeSuffix("-dev")
                val main = clean.substringBefore('-')
                val numbers = main.split('.').map { it.toIntOrNull() ?: return null }
                if (numbers.isEmpty()) return null
                val pre = if ('-' in clean) clean.substringAfter('-').split('.').filter { it.isNotEmpty() } else emptyList()
                return Version(numbers, pre)
            }
        }
    }

    /**
     * The headline of each bullet under the release's "What's new" heading: its bold opening, or else its
     * first sentence. Install, Requirements and other sections are for the GitHub page, not the TV.
     * Without such a heading, the bullets before the first heading are used.
     */
    fun headlines(markdown: String): List<String> {
        val lines = markdown.lines().map { it.trim() }
        val heading = lines.indexOfFirst { it.startsWith("#") && WHATS_NEW.containsMatchIn(it) }
        val from = heading + 1
        val section = lines.drop(from).takeWhile { !it.startsWith("#") }
        return section
            .filter { it.startsWith("- ") || it.startsWith("* ") }
            .map { headline(it.substring(2).trim()) }
            .filter { it.isNotEmpty() }
    }

    private val WHATS_NEW = Regex("""what.s new""", RegexOption.IGNORE_CASE)
    private val BOLD_OPENING = Regex("""^\*\*(.+?)\*\*""")
    private val FIRST_SENTENCE = Regex("""^(.+?[.!?])(\s|$)""")

    private fun headline(bullet: String): String {
        BOLD_OPENING.find(bullet)?.let { return plain(it.groupValues[1]) }
        val text = plain(bullet)
        return FIRST_SENTENCE.find(text)?.groupValues?.get(1) ?: text
    }

    private val LINK = Regex("""\[([^\]]*)]\([^)]*\)""")
    private val EMPHASIS = Regex("""(\*\*|__|\*|`)""")

    private fun plain(text: String): String = text.replace(LINK, "$1").replace(EMPHASIS, "").trim()
}
