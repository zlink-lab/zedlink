package dev.zedlink.app

import org.junit.Assert.*
import org.junit.Test

class UpdateFeedTest {
    private val base = "https://github.com/zlink-lab/zedlink/releases/download"
    private fun release(tag: String, draft: Boolean = false, pre: Boolean = false, assets: List<String> = listOf("update.json", "zlink-${tag.removePrefix("android-v")}.apk")) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"body":"notes $tag","html_url":"https://github.com/zlink-lab/zedlink/releases/tag/$tag",
           "assets":[${assets.joinToString(",") { """{"name":"$it","browser_download_url":"$base/$tag/$it"}""" }}]}"""
    private val sha = "a".repeat(64)
    private fun manifest(code: Int = 21, name: String = "0.5.0", apk: String = "zlink-0.5.0.apk", minSdk: Int = 26) =
        """{"versionCode":$code,"versionName":"$name","apk":"$apk","sha256":"$sha","size":1234,"signer":"AB:CD","minSdk":$minSdk}"""

    @Test fun picksNewestAndroidReleaseIgnoringOthers() {
        val json = "[" + listOf(
            """{"tag_name":"zed-v1.29.3-zlink.13","assets":[]}""",
            """{"tag_name":"gateway-v12","assets":[{"name":"update.json","browser_download_url":"$base/gateway-v12/update.json"}]}""",
            release("android-v0.5.0"), release("android-v0.10.0"), release("android-v0.9.1"),
            release("android-v0.11.0", draft = true), release("android-v0.12.0", pre = true),
            release("android-v0.13.0", assets = listOf("zlink-0.13.0.apk")),
        ).joinToString(",") + "]"
        val newest = UpdateFeed.newestRelease(json)!!
        assertEquals("android-v0.10.0", newest.tag)
        assertEquals("$base/android-v0.10.0/update.json", newest.manifestUrl)
        assertEquals("notes android-v0.10.0", newest.notes)
    }

    @Test fun noAndroidReleaseIsNull() {
        assertNull(UpdateFeed.newestRelease("[]"))
        assertNull(UpdateFeed.newestRelease("""[{"tag_name":"gateway-v12","assets":[]}]"""))
    }

    @Test fun ignoresAssetsOutsideThisRepository() {
        val json = """[{"tag_name":"android-v1.0.0","assets":[{"name":"update.json","browser_download_url":"https://evil.example/update.json"}]}]"""
        assertNull(UpdateFeed.newestRelease(json))
    }

    @Test fun versionsCompareNumerically() {
        assertEquals(listOf(0, 10, 1), UpdateFeed.version("android-v0.10.1"))
        assertNull(UpdateFeed.version("android-v0.x"))
        assertNull(UpdateFeed.version("gateway-v12"))
        assertTrue(UpdateFeed.compare(listOf(0, 10), listOf(0, 9, 9)) > 0)
        assertEquals(0, UpdateFeed.compare(listOf(1, 0), listOf(1, 0, 0)))
    }

    @Test fun manifestIsValidated() {
        val m = UpdateFeed.manifest(manifest())
        assertEquals(21, m.versionCode)
        assertEquals("abcd", m.signer)
        assertThrows(IllegalArgumentException::class.java) { UpdateFeed.manifest(manifest(code = 0)) }
        assertThrows(IllegalArgumentException::class.java) { UpdateFeed.manifest(manifest(apk = "../x.apk")) }
        assertThrows(IllegalArgumentException::class.java) { UpdateFeed.manifest(manifest().replace(sha, "zz")) }
    }

    @Test fun offersOnlyNewerMatchingBuild() {
        val r = UpdateFeed.newestRelease("[" + release("android-v0.5.0") + "]")!!
        val m = UpdateFeed.manifest(manifest())
        val offer = UpdateFeed.offer(r, m, installedVersionCode = 20, sdk = 34)!!
        assertEquals("$base/android-v0.5.0/zlink-0.5.0.apk", offer.apkUrl)
        assertNull(UpdateFeed.offer(r, m, installedVersionCode = 21, sdk = 34))
        assertNull(UpdateFeed.offer(r, UpdateFeed.manifest(manifest(minSdk = 35)), 20, sdk = 34))
        // Tag and manifest disagree → not offered.
        assertNull(UpdateFeed.offer(r, UpdateFeed.manifest(manifest(name = "0.6.0")), 20, 34))
        // APK named in the manifest is missing from the release.
        assertNull(UpdateFeed.offer(r, UpdateFeed.manifest(manifest(apk = "other.apk")), 20, 34))
    }

    @Test fun releaseBuildsLookForAnUpdateAtEveryStart() {
        val hour = 60 * 60 * 1000L
        val interval = 6 * hour
        val now = 100 * hour
        // First look after the process started: always, however recent the last one was.
        assertTrue(UpdateFeed.shouldCheck(false, now, now - 1000, false, interval))
        assertTrue(UpdateFeed.shouldCheck(false, now, 0, false, interval))
        // Later foregrounds in the same run wait for the interval.
        assertFalse(UpdateFeed.shouldCheck(false, now, now - hour, true, interval))
        assertTrue(UpdateFeed.shouldCheck(false, now, now - 7 * hour, true, interval))
        // Debug builds never look.
        assertFalse(UpdateFeed.shouldCheck(true, now, 0, false, interval))
    }
}
