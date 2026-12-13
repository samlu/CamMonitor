package com.a0soft.gphone.camonitor.update

import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.data.update.ReleaseCheckResult
import com.a0soft.gphone.camonitor.data.update.ReleaseChecker
import com.a0soft.gphone.camonitor.data.update.ReleaseInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

class ReleaseCheckerTest {

    private val sampleJson = """
        {
          "tag_name": "v2.0.0",
          "name": "CamMonitor v2.0.0",
          "html_url": "https://github.com/samlu/CamMonitor/releases/tag/v2.0.0",
          "body": "### Changes\n- Protocol v2 security hardening"
        }
    """.trimIndent()

    @Test
    fun testParseValidReleaseJson() {
        val release = ReleaseChecker.parseReleaseJson(sampleJson)
        assertNotNull(release)
        assertEquals("2.0.0", release!!.versionName)
        assertEquals("v2.0.0", release.tag)
        assertEquals("CamMonitor v2.0.0", release.title)
        assertEquals("https://github.com/samlu/CamMonitor/releases/tag/v2.0.0", release.releaseUrl)
        assertTrue(release.releaseNotes.contains("Protocol v2"))
    }

    @Test
    fun testSanitizeReleaseUrlEnforcesStrictGitHubRepoAllowlist() {
        val validUrl = "https://github.com/samlu/CamMonitor/releases/tag/v2.0.0"
        assertEquals(validUrl, ReleaseChecker.sanitizeReleaseUrl(validUrl))

        val untrustedUrls = listOf(
            "https://evil.example.com/samlu/CamMonitor/releases",
            "https://github.com.evil.com/samlu/CamMonitor/releases",
            "https://github.com/attacker/CamMonitor/releases/tag/v9.9.9",
            "https://github.com/samlu/CamMonitor/../attacker/CamMonitor/releases",
            "https://github.com/samlu/CamMonitor/%2e%2e/attacker/CamMonitor/releases",
            "https://github.com:8443/samlu/CamMonitor/releases/tag/v2.0.0",
            "http://github.com/samlu/CamMonitor/releases/tag/v2.0.0",
            "https://user:pass@github.com/samlu/CamMonitor/releases",
            "javascript:alert(1)",
            "intent://scan/#Intent;end",
            ""
        )
        for (bad in untrustedUrls) {
            assertEquals(
                "Untrusted URL must fall back to canonical releases URL: $bad",
                AppConfig.GITHUB_RELEASES_URL,
                ReleaseChecker.sanitizeReleaseUrl(bad)
            )
        }

        // Malicious html_url inside JSON is sanitized on parse
        val poisonedJson = """{"tag_name":"v2.0.1","html_url":"https://evil.example.com/apk"}"""
        val parsed = ReleaseChecker.parseReleaseJson(poisonedJson)
        assertNotNull(parsed)
        assertEquals(AppConfig.GITHUB_RELEASES_URL, parsed!!.releaseUrl)
    }

    @Test
    fun testReadBoundedUtf8RejectsOversizedPayload() {
        val small = "ok-payload"
        assertEquals(small, ReleaseChecker.readBoundedUtf8(ByteArrayInputStream(small.toByteArray()), maxBytes = 64))

        val huge = ByteArray(ReleaseChecker.MAX_RESPONSE_BYTES + 1) { 'A'.code.toByte() }
        try {
            ReleaseChecker.readBoundedUtf8(ByteArrayInputStream(huge))
            fail("Expected IllegalStateException when HTTP body exceeds 256 KB")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun testParseInvalidJsonReturnsNull() {
        assertNull(ReleaseChecker.parseReleaseJson("{ invalid json }"))
        assertNull(ReleaseChecker.parseReleaseJson("""{ "name": "Missing tag" }"""))
        assertNull(ReleaseChecker.parseReleaseJson("""{ "tag_name": "" }"""))
    }

    @Test
    fun testEvaluateReleaseWhenNewerVersionAvailable() {
        val release = ReleaseInfo(
            versionName = "2.1.0",
            tag = "v2.1.0",
            title = "v2.1.0",
            releaseUrl = "https://github.com/samlu/CamMonitor/releases/tag/v2.1.0",
            releaseNotes = "Release notes"
        )
        val result = ReleaseChecker.evaluateRelease(release, currentVersionName = "2.0.0")
        assertTrue(result is ReleaseCheckResult.UpdateAvailable)
        assertEquals("2.1.0", (result as ReleaseCheckResult.UpdateAvailable).release.versionName)
    }

    @Test
    fun testEvaluateReleaseWhenUpToDateOrOlder() {
        val same = ReleaseInfo("2.0.0", "v2.0.0", "v2.0.0", AppConfig.GITHUB_RELEASES_URL, "")
        assertEquals(ReleaseCheckResult.UpToDate, ReleaseChecker.evaluateRelease(same, currentVersionName = "2.0.0"))
        val older = ReleaseInfo("1.9.0", "v1.9.0", "v1.9.0", AppConfig.GITHUB_RELEASES_URL, "")
        assertEquals(ReleaseCheckResult.UpToDate, ReleaseChecker.evaluateRelease(older, currentVersionName = "2.0.0"))
    }

    @Test
    fun testIsAllowedApiRedirectUrlEnforcesHttpsApiGitHubOnly() {
        assertTrue(ReleaseChecker.isAllowedApiRedirectUrl("https://api.github.com/repos/samlu/CamMonitor/releases/latest"))
        assertTrue(ReleaseChecker.isAllowedApiRedirectUrl("https://api.github.com:443/repositories/123/releases/latest"))
        org.junit.Assert.assertFalse(ReleaseChecker.isAllowedApiRedirectUrl("http://api.github.com/repos/samlu/CamMonitor/releases/latest"))
        org.junit.Assert.assertFalse(ReleaseChecker.isAllowedApiRedirectUrl("https://evil.example.com/releases/latest"))
        org.junit.Assert.assertFalse(ReleaseChecker.isAllowedApiRedirectUrl("https://api.github.com.evil.com/releases/latest"))
        org.junit.Assert.assertFalse(ReleaseChecker.isAllowedApiRedirectUrl("https://user:pass@api.github.com/repos/samlu/CamMonitor/releases/latest"))
        org.junit.Assert.assertFalse(ReleaseChecker.isAllowedApiRedirectUrl("https://api.github.com:8443/repos/samlu/CamMonitor/releases/latest"))
        org.junit.Assert.assertFalse(ReleaseChecker.isAllowedApiRedirectUrl(""))
    }
}
