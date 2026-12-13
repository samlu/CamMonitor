package com.a0soft.gphone.camonitor.data.update

import com.a0soft.gphone.camonitor.BuildConfig
import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

object ReleaseChecker {
    private const val TAG = "ReleaseChecker"
    const val DEFAULT_GITHUB_RELEASE_URL = AppConfig.GITHUB_LATEST_RELEASE_API_URL
    const val MAX_RESPONSE_BYTES = 262_144 // 256 KB

    /**
     * Validates that a release URL points strictly to HTTPS on github.com under the configured
     * repository path; falls back to [AppConfig.GITHUB_RELEASES_URL] otherwise.
     */
    fun sanitizeReleaseUrl(rawUrl: String?): String {
        val candidate = rawUrl?.trim().orEmpty()
        if (candidate.isEmpty()) return AppConfig.GITHUB_RELEASES_URL
        return try {
            val uri = URI(candidate).normalize()
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            val port = uri.port
            val path = uri.rawPath.orEmpty()
            val expectedPrefix = "/${AppConfig.GITHUB_OWNER}/${AppConfig.GITHUB_REPO}/"
            val expectedExact = "/${AppConfig.GITHUB_OWNER}/${AppConfig.GITHUB_REPO}"
            val hasTraversal = path.split('/').any { it == ".." } || path.contains("%2e", ignoreCase = true)
            val pathOk = !hasTraversal && (
                path.startsWith(expectedPrefix, ignoreCase = true) ||
                    path.equals(expectedExact, ignoreCase = true)
                )
            val portOk = port == -1 || port == 443
            if (scheme == "https" && host == "github.com" && portOk && uri.userInfo == null && pathOk) {
                candidate
            } else {
                AppLogger.w(TAG, "Rejected untrusted releaseUrl: $candidate")
                AppConfig.GITHUB_RELEASES_URL
            }
        } catch (_: Exception) {
            AppConfig.GITHUB_RELEASES_URL
        }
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
            ReleaseInfo(
                versionName = versionName,
                tag = tag,
                title = title,
                releaseUrl = releaseUrl,
                releaseNotes = releaseNotes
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
            if (release.versionName.isNotEmpty() && release.versionName != currentVersionName.trim().removePrefix("v").removePrefix("V")) {
                ReleaseCheckResult.UpdateAvailable(release)
            } else {
                ReleaseCheckResult.UpToDate
            }
        }
    }

    internal fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        input.use { stream ->
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException("Update response exceeded $maxBytes bytes")
                }
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    internal fun isAllowedApiRedirectUrl(rawUrl: String?): Boolean {
        val candidate = rawUrl?.trim().orEmpty()
        if (candidate.isEmpty()) return false
        return try {
            val uri = URI(candidate).normalize()
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            val port = uri.port
            val portOk = port == -1 || port == 443
            scheme == "https" && host == "api.github.com" && portOk && uri.userInfo == null
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Connects to the GitHub release API, fetches the latest release, and compares against [currentVersionName].
     */
    suspend fun checkLatestRelease(
        currentVersionName: String = BuildConfig.VERSION_NAME,
        endpointUrl: String = DEFAULT_GITHUB_RELEASE_URL
    ): ReleaseCheckResult = withContext(Dispatchers.IO) {
        var currentUrl = endpointUrl
        var redirectsRemaining = 2
        try {
            while (true) {
                var connection: HttpURLConnection? = null
                try {
                    AppLogger.d(TAG, "Checking for latest release at: $currentUrl (current: $currentVersionName)")
                    val url = URL(currentUrl)
                    connection = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = AppConfig.UPDATE_HTTP_TIMEOUT_MS
                        readTimeout = AppConfig.UPDATE_HTTP_TIMEOUT_MS
                        setRequestProperty("Accept", "application/vnd.github+json")
                        setRequestProperty("User-Agent", "CamMonitor-Android/$currentVersionName")
                    }

                    val responseCode = connection.responseCode
                    if (responseCode in listOf(301, 302, 303, 307, 308) && redirectsRemaining > 0) {
                        val location = connection.getHeaderField("Location")
                        val resolved = location?.let { URI(currentUrl).resolve(it).toString() }
                        if (!isAllowedApiRedirectUrl(resolved)) {
                            val errorMsg = "Rejected untrusted redirect from update server"
                            AppLogger.w(TAG, "$errorMsg: $resolved")
                            return@withContext ReleaseCheckResult.Error(errorMsg)
                        }
                        currentUrl = resolved!!
                        redirectsRemaining--
                        continue
                    }

                    if (responseCode == HttpURLConnection.HTTP_OK) {
                        val response = readBoundedUtf8(connection.inputStream)
                        val release = parseReleaseJson(response)
                            ?: return@withContext ReleaseCheckResult.Error("Failed to parse release payload")

                        val result = evaluateRelease(release, currentVersionName)
                        AppLogger.i(TAG, "Update check result: ${result.javaClass.simpleName} (latest=${release.versionName})")
                        return@withContext result
                    } else {
                        val errorMsg = "HTTP $responseCode from update server"
                        AppLogger.w(TAG, errorMsg)
                        return@withContext ReleaseCheckResult.Error(errorMsg)
                    }
                } finally {
                    connection?.disconnect()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            ReleaseCheckResult.Error("Update redirect limit exceeded")
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to check update: ${e.message}")
            ReleaseCheckResult.Error(e.message ?: "Network error")
        }
    }
}
