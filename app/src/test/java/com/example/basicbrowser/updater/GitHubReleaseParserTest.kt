package com.example.basicbrowser.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseParserTest {

    @Test
    fun `compareVersions treats higher minor version with v prefix as newer`() {
        assertTrue(GitHubReleaseParser.compareVersions("v1.1.0", "1.0") > 0)
        assertTrue(GitHubReleaseParser.compareVersions("V2.0.1", "1.9.9") > 0)
    }

    @Test
    fun `compareVersions treats equivalent trailing zeros as equal`() {
        assertEquals(0, GitHubReleaseParser.compareVersions("v1.0.0", "1.0"))
        assertEquals(0, GitHubReleaseParser.compareVersions("1.0", "1.0.0"))
    }

    @Test
    fun `compareVersions treats lower remote version as older`() {
        assertTrue(GitHubReleaseParser.compareVersions("0.9.5", "1.0") < 0)
        assertTrue(GitHubReleaseParser.compareVersions("v1.0.0", "1.2") < 0)
    }

    @Test
    fun `compareVersions strips prerelease and build metadata suffixes`() {
        assertEquals(0, GitHubReleaseParser.compareVersions("v1.0.0-rc1", "1.0"))
        assertTrue(GitHubReleaseParser.compareVersions("v1.2.0-beta+build42", "1.1.5") > 0)
    }

    @Test
    fun `parseLatestReleaseJson extracts apk asset and release metadata`() {
        val json = """
            {
              "tag_name": "v1.2.0",
              "name": "ABS v1.2.0",
              "body": "- Added GitHub Releases self-updater\n- Improved Intruder filter",
              "draft": false,
              "published_at": "2026-11-30T12:00:00Z",
              "assets": [
                {
                  "name": "checksums.txt",
                  "size": 128,
                  "browser_download_url": "https://github.com/Marc-navin/Android-Burp-Suite/releases/download/v1.2.0/checksums.txt"
                },
                {
                  "name": "abs-v1.2.0-debug.apk",
                  "size": 15728640,
                  "browser_download_url": "https://github.com/Marc-navin/Android-Burp-Suite/releases/download/v1.2.0/abs-v1.2.0-debug.apk"
                }
              ]
            }
        """.trimIndent()

        val info = GitHubReleaseParser.parseLatestReleaseJson(json)
        assertNotNull(info)
        requireNotNull(info)
        assertEquals("v1.2.0", info.tagName)
        assertEquals("1.2.0", info.versionName)
        assertEquals("ABS v1.2.0", info.releaseTitle)
        assertEquals("- Added GitHub Releases self-updater\n- Improved Intruder filter", info.releaseNotes)
        assertEquals("https://github.com/Marc-navin/Android-Burp-Suite/releases/download/v1.2.0/abs-v1.2.0-debug.apk", info.apkDownloadUrl)
        assertEquals("abs-v1.2.0-debug.apk", info.apkFileName)
        assertEquals(15728640L, info.apkSizeBytes)
        assertEquals("2026-11-30T12:00:00Z", info.publishedAt)
    }

    @Test
    fun `parseLatestReleaseJson returns null for draft release`() {
        val json = """
            {
              "tag_name": "v1.2.0",
              "name": "Draft Release",
              "draft": true,
              "assets": [
                {
                  "name": "abs.apk",
                  "size": 1000,
                  "browser_download_url": "https://example.com/abs.apk"
                }
              ]
            }
        """.trimIndent()

        assertNull(GitHubReleaseParser.parseLatestReleaseJson(json))
    }

    @Test
    fun `parseLatestReleaseJson returns null when release has no apk asset`() {
        val json = """
            {
              "tag_name": "v1.2.0",
              "name": "Source Only",
              "draft": false,
              "assets": [
                {
                  "name": "source.zip",
                  "size": 5000,
                  "browser_download_url": "https://example.com/source.zip"
                }
              ]
            }
        """.trimIndent()

        assertNull(GitHubReleaseParser.parseLatestReleaseJson(json))
    }

    @Test
    fun `parseLatestReleaseJson returns null on malformed or empty json`() {
        assertNull(GitHubReleaseParser.parseLatestReleaseJson(""))
        assertNull(GitHubReleaseParser.parseLatestReleaseJson("{not valid json"))
    }
}
