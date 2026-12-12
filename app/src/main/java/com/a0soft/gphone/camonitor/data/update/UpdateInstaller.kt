package com.a0soft.gphone.camonitor.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.a0soft.gphone.camonitor.config.AppConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads only APK assets published in this app's configured GitHub Releases repository,
 * validates the APK package/version and optional GitHub SHA-256 digest, then opens Android's
 * standard package installer. Android always retains the final installation confirmation.
 */
object UpdateInstaller {
    private const val MAX_APK_BYTES = 160L * 1024L * 1024L

    suspend fun downloadAndInstall(context: Context, downloadUrl: String, expectedDigest: String?, installAfterDownload: Boolean = true) =
        withContext(Dispatchers.IO) {
            val uri = URI(downloadUrl).normalize()
            val expectedPath = "/${AppConfig.GITHUB_OWNER}/${AppConfig.GITHUB_REPO}/releases/download/"
            require(uri.scheme == "https" && uri.host.equals("github.com", ignoreCase = true) &&
                uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
                uri.rawPath.startsWith(expectedPath) && uri.rawPath.endsWith(".apk", ignoreCase = true)
            ) { "Güvenli olmayan APK indirme adresi reddedildi." }

            val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "CamMonitor-Android/${com.a0soft.gphone.camonitor.BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/vnd.android.package-archive")
            }

            val apkFile = File(File(context.cacheDir, "updates").apply { mkdirs() }, "CamMonitor-update.apk")
            val sha256 = MessageDigest.getInstance("SHA-256")
            try {
                val code = connection.responseCode
                require(code == HttpURLConnection.HTTP_OK) { "APK sunucusu HTTP $code yanıtı verdi." }
                val declaredSize = connection.contentLengthLong
                require(declaredSize <= 0L || declaredSize <= MAX_APK_BYTES) { "APK dosyası izin verilen boyutu aşıyor." }

                connection.inputStream.use { input ->
                    apkFile.outputStream().buffered().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= MAX_APK_BYTES) { "APK dosyası izin verilen boyutu aşıyor." }
                            sha256.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }

            require(apkFile.length() > 4L) { "İndirilen APK boş veya eksik." }
            val header = ByteArray(4)
            apkFile.inputStream().use { require(it.read(header) == 4) { "APK dosyası okunamadı." } }
            require(header[0] == 0x50.toByte() && header[1] == 0x4b.toByte()) { "İndirilen dosya geçerli bir APK arşivi değil." }

            if (!expectedDigest.isNullOrBlank()) {
                val expected = expectedDigest.removePrefix("sha256:").lowercase()
                val actual = sha256.digest().joinToString("") { "%02x".format(it) }
                require(actual == expected) { "APK SHA-256 doğrulaması başarısız." }
            }

            @Suppress("DEPRECATION")
            val archiveInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
                ?: throw IllegalStateException("APK paketi okunamadı.")
            require(archiveInfo.packageName == context.packageName) {
                "Bu güncelleme mevcut uygulamanın paketiyle eşleşmiyor. Eski uygulama korunuyor."
            }
            val installedInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            require(archiveInfo.longVersionCode > installedInfo.longVersionCode) {
                "İndirilen sürüm kurulu sürümden yeni değil."
            }

            if (!installAfterDownload) return@withContext apkFile

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
                throw IllegalStateException("Android'de bu uygulama için bilinmeyen uygulama yükleme iznini aç, sonra Güncelle'ye tekrar dokun.")
            }

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
        }
}
