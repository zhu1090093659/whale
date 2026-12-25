package dev.dsh.whale.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

enum class InstallFailureKind {
    NETWORK, CHECKSUM_MISSING, CHECKSUM_MISMATCH, PACKAGE_MISMATCH, DOWNGRADE, SIGNATURE_MISMATCH, INSTALLER_UNAVAILABLE, UNKNOWN,
}

class UpdateInstallException(val kind: InstallFailureKind, detail: String? = null, cause: Throwable? = null) : Exception(detail, cause)

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().toHex()
}

fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

internal fun ByteArray.toHex(): String = joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }

fun normalizeCertificateDigest(raw: String): String = raw.replace(":", "").replace(" ", "").trim().lowercase(Locale.US)

fun certificateDigestsOverlap(installed: Set<String>, archive: Set<String>): Boolean {
    if (installed.isEmpty() || archive.isEmpty()) return false
    val left = installed.map(::normalizeCertificateDigest).toSet()
    return archive.any { normalizeCertificateDigest(it) in left }
}

interface ApkInstalling {
    suspend fun downloadAndVerify(asset: ReleaseAsset, currentVersionCode: Long, onProgress: (received: Long, total: Long?) -> Unit): File
    fun canInstallPackages(): Boolean
    fun openInstallPermissionSettings(): Boolean
    fun launchInstaller(apk: File): Boolean
}

/** Downloads an APK inside the app, verifies SHA-256, package id, version and signing certificate, then hands it to Android. */
class ApkUpdateInstaller(
    context: Context,
    private val client: OkHttpClient = defaultUpdateHttpClient(),
    private val checksumSource: GitHubReleaseSource = GitHubReleaseSource(client),
) : ApkInstalling {
    private val appContext = context.applicationContext

    override suspend fun downloadAndVerify(
        asset: ReleaseAsset,
        currentVersionCode: Long,
        onProgress: (received: Long, total: Long?) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (!isSafeDownloadUrl(asset.downloadUrl)) {
            throw UpdateInstallException(InstallFailureKind.NETWORK, "untrusted download URL")
        }
        val expectedSha = try {
            asset.sha256 ?: asset.checksumUrl?.let { url ->
                checksumSource.fetchText(url)?.let { parseSha256SumText(it, asset.name) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            throw UpdateInstallException(InstallFailureKind.NETWORK, e.message, e)
        }
        if (expectedSha == null) throw UpdateInstallException(InstallFailureKind.CHECKSUM_MISSING)

        val dir = File(appContext.cacheDir, APK_DIR)
        if (!dir.exists() && !dir.mkdirs()) throw UpdateInstallException(InstallFailureKind.UNKNOWN, "cannot create update cache directory")
        val safeName = asset.name.replace(Regex("""[^A-Za-z0-9._-]"""), "_").let { if (it.endsWith(".apk")) it else "$it.apk" }
        val part = File(dir, "$safeName.part")
        val target = File(dir, safeName)
        part.delete()
        try {
            downloadToFile(asset, part, onProgress)
            val actualSha = sha256Hex(part)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                throw UpdateInstallException(InstallFailureKind.CHECKSUM_MISMATCH)
            }
            verifyApkArchive(part, currentVersionCode)
            if (target.exists() && !target.delete()) throw IOException("cannot replace cached APK")
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            // Keep only the APK we are about to install inside our own cache/apks directory.
            dir.listFiles { f -> f.isFile && f.extension == "apk" && f != target }?.forEach { stale -> stale.delete() }
            target
        } catch (t: Throwable) {
            part.delete()
            when {
                t is CancellationException -> throw t
                t is UpdateInstallException -> throw t
                else -> throw UpdateInstallException(InstallFailureKind.NETWORK, t.message, t)
            }
        }
    }

    private suspend fun downloadToFile(
        asset: ReleaseAsset,
        part: File,
        onProgress: (received: Long, total: Long?) -> Unit,
    ) {
        val request = Request.Builder().url(asset.downloadUrl).header("User-Agent", "Whale-Android").get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response body")
            val total = body.contentLength().takeIf { it > 0L } ?: asset.sizeBytes.takeIf { it > 0L }
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    var lastReport = 0L
                    onProgress(0L, total)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        received += n
                        if (received - lastReport >= 128 * 1024L) {
                            lastReport = received
                            onProgress(received, total)
                        }
                    }
                    output.flush()
                    onProgress(received, total)
                }
            }
        }
    }

    private fun verifyApkArchive(apk: File, currentVersionCode: Long) {
        val pm = appContext.packageManager
        val archive = packageInfoOf(pm, apk.absolutePath, true)
            ?: throw UpdateInstallException(InstallFailureKind.PACKAGE_MISMATCH, "APK manifest unreadable")
        if (archive.packageName != appContext.packageName) {
            throw UpdateInstallException(InstallFailureKind.PACKAGE_MISMATCH, archive.packageName)
        }
        if (archive.longVersionCode < currentVersionCode) {
            throw UpdateInstallException(InstallFailureKind.DOWNGRADE, "${archive.longVersionCode} < $currentVersionCode")
        }
        val installed = packageInfoOf(pm, appContext.packageName, false)
        val archiveCerts = certificateDigestsOf(archive)
        val installedCerts = certificateDigestsOf(installed)
        if (!certificateDigestsOverlap(installedCerts, archiveCerts)) {
            throw UpdateInstallException(InstallFailureKind.SIGNATURE_MISMATCH)
        }
    }

    private fun packageInfoOf(pm: PackageManager, pathOrPackage: String, isArchive: Boolean): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            if (isArchive) pm.getPackageArchiveInfo(pathOrPackage, flags) else pm.getPackageInfo(pathOrPackage, flags)
        } else {
            @Suppress("DEPRECATION")
            if (isArchive) pm.getPackageArchiveInfo(pathOrPackage, PackageManager.GET_SIGNING_CERTIFICATES)
            else pm.getPackageInfo(pathOrPackage, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }.getOrNull()

    private fun certificateDigestsOf(info: PackageInfo?): Set<String> {
        val signing = info?.signingInfo ?: return emptySet()
        val signatures: List<Signature> = if (signing.hasMultipleSigners()) {
            signing.apkContentsSigners?.toList().orEmpty()
        } else {
            (signing.signingCertificateHistory?.toList().orEmpty() + signing.apkContentsSigners?.toList().orEmpty())
                .distinctBy { it.toByteArray().contentHashCode() }
        }
        return signatures.mapNotNull { sig -> runCatching { sha256Hex(sig.toByteArray()) }.getOrNull() }.toSet()
    }

    override fun canInstallPackages(): Boolean = appContext.packageManager.canRequestPackageInstalls()

    fun unknownSourcesSettingsIntent(): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.fromParts("package", appContext.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun appDetailsSettingsIntent(): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", appContext.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override fun openInstallPermissionSettings(): Boolean {
        return try {
            appContext.startActivity(unknownSourcesSettingsIntent())
            true
        } catch (_: ActivityNotFoundException) {
            runCatching { appContext.startActivity(appDetailsSettingsIntent()); true }.getOrDefault(false)
        } catch (_: Throwable) {
            false
        }
    }

    override fun launchInstaller(apk: File): Boolean = runCatching {
        val uri: Uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)

    companion object {
        const val APK_DIR = "apks"
        const val APK_MIME = "application/vnd.android.package-archive"
    }
}
