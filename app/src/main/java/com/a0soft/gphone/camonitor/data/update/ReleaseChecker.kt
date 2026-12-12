package com.a0soft.gphone.camonitor.data.update

import com.a0soft.gphone.camonitor.BuildConfig
import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.HttpURLConnection
import java.net.URL

// Hardened release parsing is preserved by the sync workflow after upstream merges.
object ReleaseChecker {
    private const val TAG = "ReleaseChecker"
    const val DEFAULT_GITHUB_RELEASE_URL = AppConfig.GITHUB_LATEST_RELEASE_API_URL

    const val MAX_RESPONSE_BYTES = 262_144

    /**
     * Allow the configured fork and the upstream project page for informational release links.
     * APK installation remains restricted to the configured repository by UpdateInstaller.
     */
    fun sanitizeReleaseUrl(rawUrl: String?): String {
        val candidate = rawUrl?.trim().orEmpty()
        if (candidate.isEmpty()) return AppConfig.GITHUB_RELEASES_URL
        return try {
            val uri = URI(candidate).normalize()
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            val path = uri.rawPath.orEmpty()
            val allowedPaths = listOf(
                "/${AppConfig.GITHUB_OWNER}/${AppConfig.GITHUB_REPO}",
                "/samlu/CamMonitor"
            )
            val traversal = path.split('/').any { it == ".." } || path.contains("%2e", ignoreCase = true)
            val allowed = allowedPaths.any { path.equals(it, true) || path.startsWith("$it/", true) }
            if (scheme == "https" && host == "github.com" &&
                (uri.port == -1 || uri.port == 443) && uri.userInfo == null && !traversal && allowed
            ) candidate else AppConfig.GITHUB_RELEASES_URL
        } catch (_: Exception) {
            AppConfig.GITHUB_RELEASES_URL
        }
    }

    internal fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        input.use { stream ->
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) throw IllegalStateException("Update response exceeded $maxBytes bytes")
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    /**
     * Parses the GitHub release JSON object into a [ReleaseInfo] model.
     */
    fun parseReleaseJson(jsonStr: String): ReleaseInfo? {
        return try {
            val json = JSONObject(jsonStr)
            val tag = json.optString("tag_name", "").trim()
            if (tag.isEmpty()) return null
            val versionName = tag.removePrefix("v").removePrefix("V")
            val title = json.optString("name", "CamMonitor $tag")
            val releaseUrl = sanitizeReleaseUrl(json.optString("html_url", AppConfig.GITHUB_RELEASES_URL))
            val releaseNotes = json.optString("body", "")
            val assets = json.optJSONArray("assets")
            var apkUrl: String? = null
            var apkDigest: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val candidate = asset.optString("browser_download_url", "")
                    val expectedPrefix = "https://github.com/" + AppConfig.GITHUB_OWNER + "/" + AppConfig.GITHUB_REPO + "/releases/download/"
                    if (name.endsWith(".apk", ignoreCase = true) && candidate.startsWith(expectedPrefix)) {
                        apkUrl = candidate
                        apkDigest = asset.optString("digest", "").takeIf { it.startsWith("sha256:") }
                        break
                    }
                }
            }
            ReleaseInfo(
                versionName = versionName,
                tag = tag,
                title = title,
                releaseUrl = releaseUrl,
                releaseNotes = releaseNotes,
                apkDownloadUrl = apkUrl,
                apkDigest = apkDigest
            )
        } catch (e: Exception) {
            AppLogger.w(TAG, "Error parsing GitHub release JSON: ${e.message}")
            null
        }
    }

    /**
     * Evaluates if a given [ReleaseInfo] is newer than [currentVersionName].
     */
    fun evaluateRelease(release: ReleaseInfo, currentVersionName: String): ReleaseCheckResult {
        val remoteSemVer = SemVer.parse(release.versionName)
        val currentSemVer = SemVer.parse(currentVersionName)

        return if ((remoteSemVer != null) && (currentSemVer != null)) {
            if (remoteSemVer > currentSemVer) {
                ReleaseCheckResult.UpdateAvailable(release)
            } else {
                ReleaseCheckResult.UpToDate
            }
        } else {
            // Fallback: simple string difference if SemVer parse fails
            if (release.versionName.isNotEmpty() && release.versionName != currentVersionName.trim().removePrefix("v").removePrefix("V")) {
                ReleaseCheckResult.UpdateAvailable(release)
            } else {
                ReleaseCheckResult.UpToDate
            }
        }
    }

    /**
     * Connects to the GitHub release API, fetches the latest release, and compares against [currentVersionName].
     */
    suspend fun checkLatestRelease(
        currentVersionName: String = BuildConfig.VERSION_NAME,
        endpointUrl: String = DEFAULT_GITHUB_RELEASE_URL
    ): ReleaseCheckResult = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            AppLogger.d(TAG, "Checking for latest release at: $endpointUrl (current: $currentVersionName)")
            val url = URL(endpointUrl)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = AppConfig.UPDATE_HTTP_TIMEOUT_MS
                readTimeout = AppConfig.UPDATE_HTTP_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CamMonitor-Android/$currentVersionName")
            }

            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_OK) {
                val response = readBoundedUtf8(connection.inputStream)
                val release = parseReleaseJson(response)
                    ?: return@withContext ReleaseCheckResult.Error("Failed to parse release payload")
                
                val result = evaluateRelease(release, currentVersionName)
                AppLogger.i(TAG, "Update check result: ${result.javaClass.simpleName} (latest=${release.versionName})")
                result
            } else {
                val errorMsg = "HTTP $responseCode from update server"
                AppLogger.w(TAG, errorMsg)
                ReleaseCheckResult.Error(errorMsg)
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to check update: ${e.message}")
            ReleaseCheckResult.Error(e.message ?: "Network error")
        } finally {
            connection?.disconnect()
        }
    }
}
