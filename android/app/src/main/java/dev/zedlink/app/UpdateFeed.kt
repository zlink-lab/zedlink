package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure part of the self-update (no Android types, unit-tested): which GitHub release is the newest
 * Android build and whether it is worth offering.
 *
 * Releases are tagged `android-v<versionName>` by .github/workflows/android-release.yml, which attaches
 * the signed APK and `update.json` (see [UpdateManifest]). Zed and gateway releases share the repository,
 * so "latest release" is useless here; the list is filtered by tag prefix instead.
 */
data class AndroidRelease(
    val tag: String,
    val version: List<Int>,
    val manifestUrl: String,
    /** Asset name → download URL. */
    val assets: Map<String, String>,
    val notes: String,
    val pageUrl: String,
)

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apk: String,
    val sha256: String,
    val size: Long,
    /** SHA-256 of the signing certificate, lowercase hex. */
    val signer: String,
    val minSdk: Int,
)

data class AvailableUpdate(val release: AndroidRelease, val manifest: UpdateManifest, val apkUrl: String) {
    val versionName get() = manifest.versionName
    val versionCode get() = manifest.versionCode
}

object UpdateFeed {
    const val REPOSITORY = "zlink-lab/zedlink"
    const val RELEASES_URL = "https://api.github.com/repos/$REPOSITORY/releases?per_page=100"
    const val TAG_PREFIX = "android-v"
    const val MANIFEST_ASSET = "update.json"
    /** Assets are only ever fetched from this repository's release downloads (GitHub then redirects to its CDN). */
    const val DOWNLOAD_PREFIX = "https://github.com/$REPOSITORY/releases/download/"

    /**
     * Release builds look for a new version at every start of the app, and again when the screen
     * comes back after [intervalMs]; debug builds never do.
     */
    fun shouldCheck(debug: Boolean, now: Long, lastChecked: Long, checkedThisRun: Boolean, intervalMs: Long): Boolean =
        !debug && (!checkedThisRun || now - lastChecked > intervalMs)

    fun version(tag: String): List<Int>? {
        if (!tag.startsWith(TAG_PREFIX)) return null
        val parts = tag.removePrefix(TAG_PREFIX).split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        return parts.map { part -> part.toIntOrNull()?.takeIf { it >= 0 } ?: return null }
    }

    fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    /** Newest published (not draft, not prerelease) Android release that carries a manifest. */
    fun newestRelease(json: String): AndroidRelease? {
        val list = JSONArray(json)
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            .filter { !it.optBoolean("draft") && !it.optBoolean("prerelease") }
            .mapNotNull(::release)
            .maxWithOrNull { a, b -> compare(a.version, b.version) }
    }

    private fun release(item: JSONObject): AndroidRelease? {
        val tag = item.optString("tag_name")
        val version = version(tag) ?: return null
        val assetList = item.optJSONArray("assets") ?: return null
        val assets = (0 until assetList.length()).mapNotNull { assetList.optJSONObject(it) }
            .mapNotNull { asset ->
                val name = asset.optString("name"); val url = asset.optString("browser_download_url")
                if (name.isBlank() || !url.startsWith(DOWNLOAD_PREFIX)) null else name to url
            }.toMap()
        val manifest = assets[MANIFEST_ASSET] ?: return null
        return AndroidRelease(tag, version, manifest, assets, item.optString("body").trim(), item.optString("html_url"))
    }

    /** Throws [IllegalArgumentException] for a manifest the app must not act on. */
    fun manifest(json: String): UpdateManifest {
        val item = JSONObject(json)
        val manifest = UpdateManifest(
            versionCode = item.optInt("versionCode"),
            versionName = item.optString("versionName"),
            apk = item.optString("apk"),
            sha256 = item.optString("sha256").lowercase(),
            size = item.optLong("size"),
            signer = item.optString("signer").lowercase().replace(":", ""),
            minSdk = item.optInt("minSdk", 1),
        )
        require(manifest.versionCode > 0) { "update.json has no versionCode" }
        require(manifest.versionName.isNotBlank()) { "update.json has no versionName" }
        require(manifest.apk.endsWith(".apk") && '/' !in manifest.apk) { "update.json names no APK" }
        require(isSha256(manifest.sha256)) { "update.json has no valid sha256" }
        require(manifest.size > 0) { "update.json has no size" }
        return manifest
    }

    /** The update to offer, or null when the installed build is current or the release does not fit. */
    fun offer(release: AndroidRelease, manifest: UpdateManifest, installedVersionCode: Int, sdk: Int): AvailableUpdate? {
        if (manifest.versionCode <= installedVersionCode) return null
        if (sdk < manifest.minSdk) return null
        if (version(TAG_PREFIX + manifest.versionName) != release.version) return null
        val apkUrl = release.assets[manifest.apk] ?: return null
        return AvailableUpdate(release, manifest, apkUrl)
    }

    fun isSha256(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
