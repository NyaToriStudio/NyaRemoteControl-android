package app.nya.remote

import app.nya.remote.data.AppConfig
import app.nya.remote.data.UpdateChannel
import app.nya.remote.data.Updater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test
    fun semverComparisonAndPrereleaseOrder() {
        assertTrue(Updater.newer("0.5.6", "0.5.5"))
        assertTrue(Updater.newer("v0.10.0", "0.9.9"))
        assertTrue(Updater.newer("1.0.0", "1.0.0-beta.2"))
        assertTrue(Updater.newer("1.0.0-beta.10", "1.0.0-beta.2"))
        assertTrue(Updater.newer("1.0.0-rc.1", "1.0.0-beta.9"))
        assertTrue(Updater.newer("1.0.0-beta.1", "1.0.0-beta"))
        assertTrue(Updater.newer("1.0.0-alpha.beta", "1.0.0-alpha.1"))
        assertFalse(Updater.newer("0.5.6", "0.5.6"))
        assertFalse(Updater.newer("0.5.6", "0.5.6+build1"))
        assertFalse(Updater.newer("0.5.5", "0.5.6"))
        assertFalse(Updater.newer("1.0.0-beta.2", "1.0.0-beta.10"))
        assertFalse(Updater.newer("1.0.0-beta.1", "1.0.0"))
        assertFalse(Updater.newer("garbage", "0.5.5"))
        assertFalse(Updater.newer("1.0", "0.5.5"))
        assertFalse(Updater.newer("1.0.0-", "0.5.5"))
    }

    @Test
    fun updateChannelSmartDefaultAndConfig() {
        assertEquals(UpdateChannel.STABLE, UpdateChannel.defaultForVersion("0.5.6"))
        assertEquals(UpdateChannel.BETA, UpdateChannel.defaultForVersion("0.5.6-beta.1"))
        assertEquals(UpdateChannel.BETA, UpdateChannel.defaultForVersion("v0.5.6-rc.2+abc"))

        assertEquals(UpdateChannel.STABLE, UpdateChannel.resolve(null, "0.5.6"))
        assertEquals(UpdateChannel.BETA, UpdateChannel.resolve(null, "0.5.6-beta.1"))
        assertEquals(UpdateChannel.STABLE, UpdateChannel.resolve("stable", "0.5.6-beta.1"))
        assertEquals(UpdateChannel.BETA, UpdateChannel.resolve("BETA", "0.5.6"))
        assertEquals(UpdateChannel.BETA, UpdateChannel.resolve("unknown", "0.5.6-beta.1"))

        assertEquals(UpdateChannel.STABLE, AppConfig(updateChannel = null).effectiveUpdateChannel("0.5.6"))
        assertEquals(UpdateChannel.BETA, AppConfig(updateChannel = null).effectiveUpdateChannel("0.5.6-beta.1"))
        assertEquals(UpdateChannel.STABLE, AppConfig(updateChannel = "stable").effectiveUpdateChannel("0.5.6-beta.1"))
        assertEquals(UpdateChannel.BETA, AppConfig(updateChannel = "beta").effectiveUpdateChannel("0.5.6"))
    }

    @Test
    fun parseReleaseStableRejectsDraftAndPrerelease() {
        val stable = """
            {
                "tag_name": "v0.5.6",
                "body": "release notes",
                "html_url": "https://github.com/NyaToriStudio/NyaRemoteControl-android/releases/tag/v0.5.6",
                "draft": false,
                "prerelease": false,
                "assets": [
                    {"name": "NyaRemoteControl-Android_0.5.6.apk", "browser_download_url": "https://e/app.apk"},
                    {"name": "NyaRemoteControl-Android_0.5.6.apk.sha256", "browser_download_url": "https://e/app.apk.sha256"}
                ]
            }
        """.trimIndent()
        val parsed = Updater.parseRelease(stable, allowPrerelease = false)
        assertNotNull(parsed)
        assertEquals("0.5.6", parsed!!.version)
        assertEquals("https://e/app.apk", parsed.apkUrl)
        assertEquals("https://e/app.apk.sha256", parsed.sha256Url)

        val preFlag = stable.replace("\"prerelease\": false", "\"prerelease\": true")
        assertNull(Updater.parseRelease(preFlag, allowPrerelease = false))
        assertNotNull(Updater.parseRelease(preFlag, allowPrerelease = true))

        val preTag = stable.replace("\"v0.5.6\"", "\"v0.5.6-beta.1\"")
        assertNull(Updater.parseRelease(preTag, allowPrerelease = false))
        assertEquals("0.5.6-beta.1", Updater.parseRelease(preTag, allowPrerelease = true)?.version)

        val draft = stable.replace("\"draft\": false", "\"draft\": true")
        assertNull(Updater.parseRelease(draft, allowPrerelease = true))
    }

    @Test
    fun parseLatestForBetaPicksHighestSemverApk() {
        val list = """
            [
                {
                    "tag_name": "v9.9.9-beta.1",
                    "draft": true,
                    "prerelease": true,
                    "assets": [{"name": "a.apk", "browser_download_url": "https://e/draft.apk"}]
                },
                {
                    "tag_name": "v0.6.0-beta.2",
                    "draft": false,
                    "prerelease": true,
                    "assets": [{"name": "b2.apk", "browser_download_url": "https://e/b2.apk"}]
                },
                {
                    "tag_name": "v0.6.0-beta.10",
                    "draft": false,
                    "prerelease": true,
                    "body": "beta 10",
                    "html_url": "https://e/b10",
                    "assets": [
                        {"name": "b10.apk", "browser_download_url": "https://e/b10.apk"},
                        {"name": "b10.apk.sha256", "browser_download_url": "https://e/b10.apk.sha256"}
                    ]
                },
                {
                    "tag_name": "v0.7.0-beta.1",
                    "draft": false,
                    "prerelease": true,
                    "assets": [{"name": "notes.txt", "browser_download_url": "https://e/notes.txt"}]
                },
                {
                    "tag_name": "v0.5.6",
                    "draft": false,
                    "prerelease": false,
                    "assets": [{"name": "stable.apk", "browser_download_url": "https://e/stable.apk"}]
                }
            ]
        """.trimIndent()
        val best = Updater.parseLatestForBeta(list)
        assertNotNull(best)
        assertEquals("0.6.0-beta.10", best!!.version)
        assertEquals("https://e/b10.apk", best.apkUrl)

        val stableBeatsBeta = """
            [
                {
                    "tag_name": "v0.6.0-beta.10",
                    "draft": false,
                    "prerelease": true,
                    "assets": [{"name": "b10.apk", "browser_download_url": "https://e/b10.apk"}]
                },
                {
                    "tag_name": "v0.6.0",
                    "draft": false,
                    "prerelease": false,
                    "assets": [{"name": "rel.apk", "browser_download_url": "https://e/rel.apk"}]
                }
            ]
        """.trimIndent()
        assertEquals("0.6.0", Updater.parseLatestForBeta(stableBeatsBeta)?.version)
        assertNull(Updater.parseLatestForBeta("[]"))
    }
}
