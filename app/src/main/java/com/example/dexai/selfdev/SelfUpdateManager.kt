package com.example.dexai.selfdev

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable
data class ApkBackupMeta(
    val fileName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sha256: String,
    val certSha256: String,
    val sizeBytes: Long,
    val timestamp: Long
)

data class ApkInspectionResult(
    val valid: Boolean,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sha256: String,
    val certSha256: String,
    val signatureMatchesInstalled: Boolean,
    val message: String
)

/**
 * Safe APK backup, signing-certificate verification, user-confirmed installation via FileProvider,
 * and last-working-APK rollback manager. Zero silent self-installs without user consent.
 */
class SelfUpdateManager(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val backupDir = File(context.filesDir, "apk_backups").apply { mkdirs() }
    private val backupApk = File(backupDir, "last_working.apk")
    private val backupMetaFile = File(backupDir, "last_working.json")

    fun canRequestPackageInstalls(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else true
    }.getOrDefault(false)

    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
        }
    }

    fun getCurrentBackupMeta(): ApkBackupMeta? = runCatching {
        if (!backupApk.exists() || !backupMetaFile.exists()) return null
        json.decodeFromString<ApkBackupMeta>(backupMetaFile.readText(Charsets.UTF_8))
    }.getOrNull()

    fun backupCurrentApk(): Result<ApkBackupMeta> = runCatching {
        val srcPath = context.applicationInfo.sourceDir
        val src = File(srcPath)
        require(src.exists() && src.isFile) { "Installed APK sourceDir not accessible: $srcPath" }
        backupDir.mkdirs()
        src.copyTo(backupApk, overwrite = true)

        val pkgInfo = getInstalledPackageInfo()
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        val meta = ApkBackupMeta(
            fileName = backupApk.name,
            packageName = pkgInfo.packageName,
            versionName = pkgInfo.versionName ?: "?",
            versionCode = versionCode,
            sha256 = sha256(backupApk),
            certSha256 = installedCertSha256(),
            sizeBytes = backupApk.length(),
            timestamp = System.currentTimeMillis()
        )
        backupMetaFile.writeText(json.encodeToString(meta), Charsets.UTF_8)
        meta
    }

    fun inspectApk(apkFile: File): ApkInspectionResult {
        if (!apkFile.exists() || !apkFile.isFile) {
            return ApkInspectionResult(false, "", "", 0, "", "", false, "APK not found: ${apkFile.path}")
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        @Suppress("DEPRECATION")
        val archive = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return ApkInspectionResult(false, "", "", 0, sha256(apkFile), "", false, "Invalid APK archive: ${apkFile.name}")

        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archive.longVersionCode else @Suppress("DEPRECATION") archive.versionCode.toLong()
        val archiveCert = extractCertSha256(archive)
        val installedCert = installedCertSha256()
        val certMatches = installedCert.isNotBlank() && archiveCert == installedCert
        val samePkg = archive.packageName == context.packageName
        val summary = buildString {
            append("pkg=${archive.packageName} v${archive.versionName ?: "?"} ($versionCode), ")
            append("certMatch=${if (certMatches) "YES" else "NO"}, ")
            append("sameApp=${if (samePkg) "YES" else "NO (side-by-side)"}")
        }
        return ApkInspectionResult(
            valid = true,
            packageName = archive.packageName,
            versionName = archive.versionName ?: "?",
            versionCode = versionCode,
            sha256 = sha256(apkFile),
            certSha256 = archiveCert,
            signatureMatchesInstalled = certMatches,
            message = summary
        )
    }

    fun launchInstaller(apkFile: File): Result<String> = runCatching {
        val check = inspectApk(apkFile)
        require(check.valid) { check.message }
        if (check.packageName == context.packageName && !check.signatureMatchesInstalled) {
            error("Signing certificate mismatch! Installing this APK would break updates or erase data. Use the same keystore.")
        }
        if (!canRequestPackageInstalls()) {
            openInstallPermissionSettings()
            error("Enable 'Install unknown apps' permission for DexAI in Android Settings, then retry.")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
        "Opened Android installer for ${apkFile.name} (${check.message}). User confirmation required."
    }

    fun rollbackToBackup(): Result<String> {
        if (!backupApk.exists()) {
            return Result.failure(IllegalStateException("No backup APK found. Run apk_backup before installing updates."))
        }
        return launchInstaller(backupApk)
    }

    fun backupFile(): File = backupApk

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    } else {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
    }

    private fun installedCertSha256(): String = runCatching {
        extractCertSha256(getInstalledPackageInfo())
    }.getOrDefault("")

    @Suppress("DEPRECATION")
    private fun extractCertSha256(info: android.content.pm.PackageInfo): String {
        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
                ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()?.toByteArray()
        } else {
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return ""
        return MessageDigest.getInstance("SHA-256").digest(sigBytes)
            .joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }
}
