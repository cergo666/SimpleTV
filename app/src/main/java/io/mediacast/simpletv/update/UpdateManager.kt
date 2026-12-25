package io.mediacast.simpletv.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.mediacast.simpletv.BuildConfig
import io.mediacast.simpletv.data.Http
import java.io.File
import java.io.IOException
import java.security.MessageDigest

data class AppUpdate(
    val version: String,
    val assetName: String,
    val downloadUrl: String,
    val sha256: String,
    val releaseUrl: String,
)

enum class UpdateInstallResult { OPENED, NEEDS_PERMISSION, FAILED }

/** Проверка и установка APK из GitHub Releases без обращений к REST API. */
object UpdateManager {
    private const val RELEASE_BASE = "https://github.com/cergo666/SimpleTV/releases"
    private const val CHECKSUMS_URL = "$RELEASE_BASE/latest/download/SHA256SUMS"
    private const val MAX_APK_BYTES = 150L * 1024 * 1024
    private val apkAssetRegex = Regex("""^SimpleTV-(\d+\.\d+\.\d+)\.apk$""")
    private val checksumLineRegex = Regex("""^([0-9a-fA-F]{64})\s+\*?(\S+)$""")

    private fun userAgent() = "SimpleTV/${BuildConfig.VERSION_NAME}"

    fun check(currentVersion: String): AppUpdate? {
        val body = Http.getText(
            CHECKSUMS_URL,
            userAgent(),
            mapOf("Accept" to "text/plain"),
        )
        return parseChecksums(body, currentVersion)
    }

    internal fun parseChecksums(body: String, currentVersion: String): AppUpdate? {
        for (rawLine in body.lineSequence()) {
            val match = checksumLineRegex.matchEntire(rawLine.trim()) ?: continue
            val hash = match.groupValues[1].lowercase()
            val name = match.groupValues[2]
            val versionMatch = apkAssetRegex.matchEntire(name) ?: continue
            val version = versionMatch.groupValues[1]
            if (!isNewer(version, currentVersion)) return null
            return AppUpdate(
                version = version,
                assetName = name,
                downloadUrl = "$RELEASE_BASE/download/v$version/$name",
                sha256 = hash,
                releaseUrl = "$RELEASE_BASE/tag/v$version",
            )
        }
        return null
    }

    fun download(context: Context, update: AppUpdate, onProgress: (Float) -> Unit): File {
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(directory, update.assetName)
        val expected = update.sha256.lowercase()
        if (target.isFile && sha256(target) == expected) return target

        val temporary = File(directory, "${update.assetName}.part")
        try {
            Http.open(
                update.downloadUrl,
                userAgent(),
                headers = mapOf("Accept" to "application/octet-stream"),
            ).use { response ->
                if (!response.ok) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("Empty response")
                val total = response.contentLength
                if (total > MAX_APK_BYTES) throw IOException("APK is too large")
                var written = 0L
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = body.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > MAX_APK_BYTES) throw IOException("APK is too large")
                        output.write(buffer, 0, read)
                        if (total > 0) onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }

            if (sha256(temporary) != expected) {
                throw IOException("Checksum mismatch")
            }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            onProgress(1f)
            return target
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
    }

    fun install(context: Context, file: File): UpdateInstallResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri(),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return UpdateInstallResult.NEEDS_PERMISSION
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        return if (
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }.isSuccess
        ) {
            UpdateInstallResult.OPENED
        } else {
            UpdateInstallResult.FAILED
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun isNewer(remote: String, current: String): Boolean {
        fun parts(value: String) = value
            .removePrefix("v")
            .substringBefore('-')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }
        val remoteParts = parts(remote)
        val currentParts = parts(current)
        for (i in 0 until maxOf(remoteParts.size, currentParts.size)) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }
}
