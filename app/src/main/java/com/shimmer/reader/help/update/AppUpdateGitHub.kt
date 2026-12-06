package com.shimmer.reader.help.update

import androidx.annotation.Keep
import com.shimmer.reader.constant.AppConst
import com.shimmer.reader.exception.NoStackTraceException
import com.shimmer.reader.help.coroutine.Coroutine
import com.shimmer.reader.help.http.newCallResponse
import com.shimmer.reader.help.http.secureHttpClient
import com.shimmer.reader.help.http.text
import com.shimmer.reader.utils.GSON
import com.shimmer.reader.utils.fromJsonArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout

@Keep
@Suppress("unused")
object AppUpdateGitHub : AppUpdate.AppUpdateInterface {

    /** 本产品唯一的发布仓库。换仓库只改这一处。 */
    private const val RELEASES_URL =
        "https://api.github.com/repos/Kdkdmwnwdkd/-legado-build/releases?per_page=10"

    /** 单次尝试（镜像或直连）的上限，两次合计仍小于 check() 的总超时 */
    private const val ATTEMPT_TIMEOUT_MS = 6000L

    private val checkVariant: AppVariant
        get() = AppVariant.OFFICIAL

    private suspend fun getLatestRelease(): List<AppReleaseInfo> {
        // 默认走加速镜像，镜像挂掉或返回的不是 JSON 时自动回退直连，
        // 保证「检查更新」不会因为一个第三方服务失效就彻底不可用。
        // 两次尝试各自限时，否则镜像一直挂着会把整个检查的超时吃满，直连根本没机会跑。
        val proxied = AppUpdateConfig.applyGithubProxy(RELEASES_URL)
        val raw = if (proxied == RELEASES_URL) {
            withTimeout(ATTEMPT_TIMEOUT_MS) { loadReleases(RELEASES_URL) }
        } else {
            runCatching { withTimeout(ATTEMPT_TIMEOUT_MS) { loadReleases(proxied) } }
                .getOrElse { proxyError ->
                    runCatching { withTimeout(ATTEMPT_TIMEOUT_MS) { loadReleases(RELEASES_URL) } }
                        .getOrElse { directError ->
                            // 以前这里抛的是镜像的异常，用户看到「出错(503)」，
                            // 实际是直连被墙，看不出到底哪条路出了问题。
                            val proxyReason = proxyError.message ?: proxyError.javaClass.simpleName
                            val directReason = directError.message ?: directError.javaClass.simpleName
                            throw NoStackTraceException("获取新版本出错：镜像 $proxyReason；直连 $directReason")
                        }
                }
        }
        return raw
            // 本仓库同时发正式版和 nightly（prerelease），两种都要能被识别，
            // 否则装了 nightly 的用户永远「已是最新」。
            .flatMap { it.gitReleaseToAppReleaseInfo() }
            // 资产名里没有版本号的（早期命名）跳过，避免提示了更新却无法比较大小
            .filter { it.versionCode > 0L || it.versionName.isNotBlank() }
            .sortedWith(
                compareByDescending<AppReleaseInfo> { it.versionCode }
                    // 同版本的 arm64/v7a 包时间戳一样，甚至可能差几秒，
                    // ABI 必须排在时间前面，否则仍可能选到 v7a 包
                    .thenByDescending { it.matchesPrimaryAbi }
                    .thenByDescending { it.createdAt }
            )
    }

    private suspend fun loadReleases(url: String): List<GithubRelease> {
        val res = secureHttpClient.newCallResponse {
            url(url)
        }
        if (!res.isSuccessful) {
            throw NoStackTraceException("获取新版本出错(${res.code})")
        }
        val body = res.body.text()
        if (body.isBlank()) {
            throw NoStackTraceException("获取新版本出错")
        }
        return GSON.fromJsonArray<GithubRelease>(body)
            .getOrElse {
                throw NoStackTraceException("获取新版本出错" + it.localizedMessage)
            }
    }

    override fun check(
        scope: CoroutineScope,
    ): Coroutine<AppUpdate.UpdateInfo> {
        return Coroutine.async(scope) {
            checkNow()
        }.timeout(15000)
    }

    suspend fun checkNow(): AppUpdate.UpdateInfo {
        val current = AppConst.appInfo
        return getLatestRelease()
            .filter { it.appVariant == checkVariant }
            .filter { it.supportsDeviceAbi() }
            // 版本名不是数字形式（例如 tag 是 nightly 又解析不出资产名）时直接跳过，
            // 否则会拿 "nightly" 和 "3.26.x" 做字符串比较，永远提示有新版本。
            .filter {
                it.versionCode > 0L ||
                    Regex("""^\d+(?:\.\d+)+""").containsMatchIn(it.versionName)
            }
            .firstOrNull {
                if (it.versionCode > 0L) {
                    it.versionCode > current.versionCode
                } else {
                    AppUpdate.compareVersionName(it.versionName, current.versionName) > 0
                }
            }
            ?.let {
                AppUpdate.UpdateInfo(
                    tagName = it.versionName.ifBlank { it.tagName },
                    updateLog = it.note,
                    downloadUrl = AppUpdateConfig.applyGithubProxy(it.downloadUrl),
                    fileName = it.name,
                    versionCode = it.versionCode
                )
            }
            ?: throw AppUpdate.latestVersionError()
    }
}
