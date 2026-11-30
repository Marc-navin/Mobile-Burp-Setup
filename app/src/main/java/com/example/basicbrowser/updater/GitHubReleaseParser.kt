package com.example.basicbrowser.updater

import org.json.JSONObject

/**
 * Parsed metadata for a published GitHub Release containing an APK asset.
 */
data class GitHubReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseTitle: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long,
    val publishedAt: String
)

object GitHubReleaseParser {

    /**
     * Parses a GitHub Releases `/releases/latest` JSON payload.
     *
     * Ignores draft releases and releases without a `.apk` asset. Returns `null` on invalid JSON
     * or missing `.apk` assets.
     */
    fun parseLatestReleaseJson(json: String): GitHubReleaseInfo? {
        if (json.isBlank()) return null
        return try {
            val root = JSONObject(json)
            if (root.optBoolean("draft", false)) return null

            val tagName = root.optString("tag_name", "").trim()
            if (tagName.isEmpty() || tagName == "null") return null

            val versionName = tagName.trimStart('v', 'V').ifEmpty { tagName }
            val rawName = root.optString("name", "").trim()
            val releaseTitle = if (rawName.isEmpty() || rawName == "null") tagName else rawName
            val releaseNotes = root.optString("body", "").let { if (it == "null") "" else it }
            val publishedAt = root.optString("published_at", "").let { if (it == "null") "" else it }

            val assets = root.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name", "").trim()
                val downloadUrl = asset.optString("browser_download_url", "").trim()
                if (assetName.endsWith(".apk", ignoreCase = true) && downloadUrl.isNotEmpty() && downloadUrl != "null") {
                    val sizeBytes = asset.optLong("size", 0L).coerceAtLeast(0L)
                    return GitHubReleaseInfo(
                        tagName = tagName,
                        versionName = versionName,
                        releaseTitle = releaseTitle,
                        releaseNotes = releaseNotes,
                        apkDownloadUrl = downloadUrl,
                        apkFileName = assetName,
                        apkSizeBytes = sizeBytes,
                        publishedAt = publishedAt
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Compares two SemVer-like version strings (e.g. `"v1.1.0"` vs `"1.0"`).
     *
     * Strips leading `v`/`V` and ignores `-prerelease` / `+build` suffixes for numeric segment
     * comparison. Returns `> 0` if [remoteVersion] is newer than [currentVersion], `0` if equal,
     * and `< 0` if older.
     */
    fun compareVersions(remoteVersion: String, currentVersion: String): Int {
        val remoteParts = parseNumericSegments(remoteVersion)
        val currentParts = parseNumericSegments(currentVersion)
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r.compareTo(c)
        }
        return 0
    }

    private fun parseNumericSegments(version: String): List<Int> {
        val core = version.trim()
            .trimStart('v', 'V')
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (core.isEmpty()) return listOf(0)
        return core.split('.').map { seg ->
            seg.trim().toIntOrNull() ?: seg.trim().takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }
}
