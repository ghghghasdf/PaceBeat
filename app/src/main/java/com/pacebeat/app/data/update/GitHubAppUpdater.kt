package com.pacebeat.app.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.pacebeat.app.domain.contract.AppUpdater
import com.pacebeat.app.domain.model.AppReleaseInfo
import com.pacebeat.app.domain.model.UpdateUiState
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

internal fun compatibleSigners(
    installed: List<ByteArray>,
    archive: List<ByteArray>,
    archiveHistory: List<ByteArray>
): Boolean {
    if (installed.isEmpty() || archive.isEmpty()) return false
    val sha256 = MessageDigest.getInstance("SHA-256")
    fun digest(cert: ByteArray) = sha256.digest(cert).toList()
    val current = installed.map(::digest).toSet()
    if (current == archive.map(::digest).toSet()) return true
    // Rotation must descend from the installed signer, not merely share an older ancestor.
    return installed.size == 1 && archive.size == 1 && archiveHistory.any { digest(it) in current }
}

class GitHubAppUpdater(
    private val context: Context,
    private val client: OkHttpClient,
    private val appScope: CoroutineScope,
    override val currentVersionName: String,
    private val repoOwner: String = "ghghghasdf",
    private val repoName: String = "PaceBeat"
) : AppUpdater {
    private val status = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    override val state = status.asStateFlow()

    private fun begin(next: UpdateUiState): Boolean {
        val current = status.value
        if (current is UpdateUiState.Checking || current is UpdateUiState.Downloading) return false
        return status.compareAndSet(current, next)
    }

    override fun checkForUpdates(silent: Boolean) {
        if (!begin(UpdateUiState.Checking)) return
        appScope.launch(Dispatchers.IO) {
            status.value = try {
                val request = Request.Builder()
                    .url("https://api.github.com/repos/$repoOwner/$repoName/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "PaceBeat-Android")
                    .build()
                val result = client.newCall(request).execute().use { response ->
                    if (response.code == 404) return@use ReleaseParseResult.DraftOrPrerelease
                    check(response.isSuccessful)
                    VersionComparator.parseLatestRelease(checkNotNull(response.body).string())
                }
                val upToDate = if (silent) UpdateUiState.Idle else UpdateUiState.UpToDate(currentVersionName)
                when (result) {
                    is ReleaseParseResult.Valid ->
                        if (VersionComparator.isNewer(result.release.versionTag, currentVersionName)) {
                            UpdateUiState.Available(result.release)
                        } else upToDate
                    ReleaseParseResult.DraftOrPrerelease -> upToDate
                    is ReleaseParseResult.NoApkAsset ->
                        if (!silent && VersionComparator.isNewer(result.versionTag, currentVersionName)) {
                            UpdateUiState.Error("새 버전(${result.versionTag})에 설치용 APK 파일이 아직 첨부되지 않았습니다.")
                        } else upToDate
                    ReleaseParseResult.InvalidPayload ->
                        if (silent) UpdateUiState.Idle
                        else UpdateUiState.Error("릴리즈 정보를 해석할 수 없습니다. 잠시 후 다시 시도해 주세요.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (silent) UpdateUiState.Idle else UpdateUiState.Error("업데이트를 확인할 수 없습니다. 다시 시도해 주세요.")
            }
        }
    }

    override fun downloadAndInstall(release: AppReleaseInfo) {
        if (!begin(UpdateUiState.Downloading(release, 0f))) return
        appScope.launch(Dispatchers.IO) {
            val apk = try {
                download(release)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status.value = UpdateUiState.Error("업데이트 다운로드에 실패했습니다. 다시 시도해 주세요.")
                return@launch
            }
            launchInstaller(release, apk)
        }
    }

    private suspend fun download(release: AppReleaseInfo): File {
        require(VersionComparator.isHttpsUrl(release.apkDownloadUrl))
        val dir = File(context.cacheDir, "updates")
        check(dir.isDirectory || dir.mkdirs())
        for (file in checkNotNull(dir.listFiles())) {
            if (file.isFile && file.extension in setOf("apk", "part")) check(file.delete())
        }
        val safeTag = release.versionTag.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir, "PaceBeat-$safeTag.apk")
        val part = File(dir, "${target.name}.part")
        val request = Request.Builder().url(release.apkDownloadUrl).build()
        try {
            client.newCall(request).execute().use { response ->
                check(response.isSuccessful && response.request.url.isHttps)
                val body = checkNotNull(response.body)
                val total = release.apkSizeBytes.takeIf { it > 0 } ?: body.contentLength()
                val step = maxOf(64L * 1024, total / 100)
                var written = 0L
                var reported = 0L
                val input = body.byteStream()
                part.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                        written += count
                        if (total > 0 && written - reported >= step) {
                            status.value = UpdateUiState.Downloading(release, (written.toFloat() / total).coerceAtMost(1f))
                            reported = written
                        }
                    }
                }
                check(written > 0 && (total <= 0 || written == total))
            }
            currentCoroutineContext().ensureActive()
            check(part.renameTo(target))
            status.value = UpdateUiState.Downloading(release, 1f)
            return target
        } finally {
            part.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun isValidUpdate(apkFile: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
        if (archive.packageName != context.packageName) return false
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (PackageInfoCompat.getLongVersionCode(archive) <= PackageInfoCompat.getLongVersionCode(installed)) {
            return false
        }
        fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28) {
            signingInfo?.apkContentsSigners.orEmpty()
        } else signatures.orEmpty()
        val history = if (Build.VERSION.SDK_INT >= 28) {
            archive.signingInfo?.signingCertificateHistory.orEmpty().map { it.toByteArray() }
        } else emptyList()
        return compatibleSigners(
            installed.signers().map { it.toByteArray() },
            archive.signers().map { it.toByteArray() },
            history
        )
    }

    private fun launchInstaller(release: AppReleaseInfo, apkFile: File) {
        status.value = try {
            if (!apkFile.isFile) {
                UpdateUiState.Error("설치 파일을 찾을 수 없습니다. 다시 다운로드해 주세요.")
            } else if (!runCatching { isValidUpdate(apkFile) }.getOrDefault(false)) {
                apkFile.delete()
                UpdateUiState.Error("다운로드한 설치 파일의 패키지, 버전 또는 서명이 PaceBeat 업데이트에 적합하지 않습니다.")
            } else if (!context.packageManager.canRequestPackageInstalls()) {
                UpdateUiState.PermissionRequired(release, apkFile.absolutePath)
            } else {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                UpdateUiState.ReadyToInstall(release, apkFile.absolutePath)
            }
        } catch (_: Exception) {
            UpdateUiState.Error("설치 프로그램을 열 수 없습니다.")
        }
    }

    override fun retryPendingInstall() {
        val current = status.value
        val (release, path) = when (current) {
            is UpdateUiState.PermissionRequired -> current.release to current.apkFilePath
            is UpdateUiState.ReadyToInstall -> current.release to current.apkFilePath
            else -> return
        }
        if (status.compareAndSet(current, UpdateUiState.Downloading(release, 1f))) {
            appScope.launch(Dispatchers.IO) { launchInstaller(release, File(path)) }
        }
    }

    override fun openUnknownSourcesSettings() {
        try {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            status.value = UpdateUiState.Error("앱 설치 권한 설정을 열 수 없습니다.")
        }
    }

    override fun dismissUpdateDialog() {
        status.update {
            when (it) {
                is UpdateUiState.Available -> it.copy(dismissed = true)
                is UpdateUiState.ReadyToInstall, is UpdateUiState.PermissionRequired,
                is UpdateUiState.Error -> UpdateUiState.Idle
                else -> it
            }
        }
    }
}
