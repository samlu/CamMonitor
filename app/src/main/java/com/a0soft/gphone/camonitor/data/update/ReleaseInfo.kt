package com.a0soft.gphone.camonitor.data.update

/** Metadata for a detected GitHub release and its installable APK asset. */
data class ReleaseInfo(
    val versionName: String,
    val tag: String,
    val title: String,
    val releaseUrl: String,
    val releaseNotes: String,
    val apkDownloadUrl: String? = null,
    val apkDigest: String? = null
)
