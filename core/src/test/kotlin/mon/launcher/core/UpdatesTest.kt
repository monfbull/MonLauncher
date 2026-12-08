package mon.launcher.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatesTest {
    private fun newer(a: String, b: String) = Updates.compareVersions(a, b) > 0

    @Test
    fun `later betas and releases are newer`() {
        assertTrue(newer("0.2.0-beta.2", "0.2.0-beta.1"))
        assertTrue(newer("0.2.0-beta.10", "0.2.0-beta.9"))
        assertTrue(newer("0.2.0", "0.2.0-beta.3"))
        assertTrue(newer("0.2.0-beta.1", "0.1.0-beta.3"))
        assertTrue(newer("0.10.0", "0.9.5"))
        assertTrue(newer("1.0", "0.9.9"))
        assertFalse(newer("0.2.0-beta.1", "0.2.0-beta.1"))
        assertFalse(newer("0.2.0-beta.3", "0.2.0"))
        assertTrue(newer("0.2.0-rc.1", "0.2.0-beta.4"))
    }

    @Test
    fun `a dev build counts as the version it builds towards`() {
        assertFalse(newer("0.2.0-beta.2", "0.2.0-beta.2-dev"))
        assertFalse(newer("0.2.0-beta.1", "0.2.0-beta.2-dev"))
        assertTrue(newer("0.2.0-beta.3", "0.2.0-beta.2-dev"))
    }

    @Test
    fun `the tag's v and unreadable versions`() {
        assertEquals(0, Updates.compareVersions("v0.2.0", "0.2.0"))
        assertFalse(newer("nightly", "0.2.0"))
        assertTrue(newer("0.2.0", "garbage"))
    }

    private fun release(tag: String = "v0.2.0-beta.2", assetName: String = "MonLauncher.apk", url: String = "https://github.com/monfbull/MonLauncher/releases/download/v0.2.0-beta.2/MonLauncher.apk") = """
        {"tag_name": "$tag", "name": "MonLauncher 0.2.0-beta.2", "draft": false, "prerelease": false,
         "body": "Notes here",
         "assets": [
           {"name": "mapping.txt", "size": 10, "browser_download_url": "https://example.com/mapping.txt"},
           {"name": "$assetName", "size": 4332325, "browser_download_url": "$url"}
         ]}
    """.trimIndent()

    @Test
    fun `reads the latest release`() {
        val r = Updates.parseLatest(release())!!
        assertEquals("0.2.0-beta.2", r.version)
        assertEquals("Notes here", r.notes)
        assertEquals(4332325, r.apkSize)
        assertTrue(r.apkUrl.endsWith("/v0.2.0-beta.2/MonLauncher.apk"))
        assertTrue(Updates.isNewer(r, "0.2.0-beta.1"))
        assertFalse(Updates.isNewer(r, "0.2.0-beta.2"))
    }

    @Test
    fun `a release without the APK, or with a plain http link, is ignored`() {
        assertNull(Updates.parseLatest(release(assetName = "Other.apk")))
        assertNull(Updates.parseLatest(release(url = "http://example.com/MonLauncher.apk")))
        assertNull(Updates.parseLatest("""{"tag_name": "v1.0", "assets": []}"""))
    }

    @Test
    fun `checks once a day, and again if the clock went back`() {
        val day = Updates.CHECK_EVERY_MS
        assertTrue(Updates.needsCheck(0, day))
        assertFalse(Updates.needsCheck(1000, 1000 + day - 1))
        assertTrue(Updates.needsCheck(5000, 1000))
        assertTrue(Updates.needsCheck(1000, 1000 + Updates.SETTINGS_CHECK_AFTER_MS, Updates.SETTINGS_CHECK_AFTER_MS))
    }

    @Test
    fun `only the headlines of What's new are shown`() {
        val notes = """
            MonLauncher is a **clean** home screen.

            ## What's new

            - **Memory no longer grows with use.** Each wallpaper change used to leave the old one. (#3, #5)
            * **Smoother.** Slow frames dropped.
            - Phone photos show the right way up. Portrait photos could show sideways. See [#12](https://x).

            ## Install

            - Enter Downloader code **9324705** on the TV.
        """.trimIndent()
        assertEquals(
            listOf("Memory no longer grows with use.", "Smoother.", "Phone photos show the right way up."),
            Updates.headlines(notes),
        )
    }

    @Test
    fun `without a What's new heading, the bullets before the first heading`() {
        assertEquals(listOf("Fixed a crash."), Updates.headlines("Small fix.\n\n- **Fixed a crash.** On start.\n\n## Install\n- Use adb."))
        assertEquals(emptyList(), Updates.headlines("Just a paragraph."))
    }
}
