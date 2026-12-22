package com.shimmer.reader.help.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 更新链路上不依赖 Android 的纯逻辑：代理地址拼接、旧命名兜底、渠道判定。
 * 这些地方写错了会直接让「检查更新」永久提示已是最新或下到别的渠道包。
 */
class AppUpdateLogicTest {

    private fun asset(
        name: String,
        contentType: String = "application/vnd.android.package-archive",
        state: String = "uploaded",
        createdAt: String = "2026-12-22T04:49:46Z"
    ) = Asset(
        apkUrl = "https://example.com/$name",
        contentType = contentType,
        createdAt = createdAt,
        downloadCount = 0,
        id = 1,
        name = name,
        state = state,
        url = "https://api.github.com/repos/x/y/releases/assets/1"
    )

    @Test
    fun `代理模板支持 dollar 花括号占位符`() {
        val url = "https://api.github.com/repos/x/y/releases"
        assertEquals(
            "https://gh-proxy.com/$url",
            AppUpdateConfig.buildProxiedUrl("https://gh-proxy.com/\${url}", url)
        )
    }

    @Test
    fun `代理模板支持普通花括号占位符`() {
        val url = "https://api.github.com/repos/x/y/releases"
        assertEquals(
            "https://mirror.example/$url",
            AppUpdateConfig.buildProxiedUrl("https://mirror.example/{url}", url)
        )
    }

    @Test
    fun `代理模板只写前缀时自动补斜杠`() {
        val url = "https://example.com/a.apk"
        assertEquals(
            "https://mirror.example/$url",
            AppUpdateConfig.buildProxiedUrl("https://mirror.example/", url)
        )
        assertEquals(
            "https://mirror.example/$url",
            AppUpdateConfig.buildProxiedUrl("  https://mirror.example  ", url)
        )
    }

    @Test
    fun `默认代理模板拼出来是可用地址`() {
        val url = "https://example.com/a.apk"
        assertEquals(
            "https://gh-proxy.com/$url",
            AppUpdateConfig.buildProxiedUrl(AppUpdateConfig.DEFAULT_PROXY_TEMPLATE, url)
        )
    }

    @Test
    fun `旧命名兜底能解析出版本号`() {
        assertEquals(
            110817L,
            AppUpdate.versionCodeFromFileName("shimmer_3.26.110817_110817.apk")
        )
        assertEquals(
            29965220L,
            AppUpdate.versionCodeFromFileName("shimmer-arm64-v8a_app_3.26.12221226_29965220.apk")
        )
    }

    @Test
    fun `不含版本号的资产名返回零`() {
        assertEquals(0L, AppUpdate.versionCodeFromFileName("app-app-release.apk"))
        assertEquals(0L, AppUpdate.versionCodeFromFileName("nightly.apk"))
    }

    @Test
    fun `UpdateInfo 从文件名推断版本号`() {
        val info = AppUpdate.UpdateInfo(
            tagName = "shimmer-v3.26.12221226",
            updateLog = "",
            downloadUrl = "",
            fileName = "shimmer-arm64-v8a_app_3.26.12221226_29965220.apk"
        )
        assertEquals(29965220L, info.versionCode)
    }

    @Test
    fun `版本名比较容忍 v 前缀与尾部补零`() {
        assertEquals(0, AppUpdate.compareVersionName("v3.26.1201", "3.26.1201"))
        assertEquals(0, AppUpdate.compareVersionName("3.26", "3.26.0"))
        assertTrue(AppUpdate.compareVersionName("v3.26.1202", "3.26.1201") > 0)
        assertTrue(AppUpdate.compareVersionName("3.26.1109", "3.26.1110") < 0)
    }

    @Test
    fun `资产渠道标记按明确后缀判定`() {
        assertEquals(
            AppVariant.BETA_RELEASEA,
            asset("shimmer-3.26.1-releaseA.apk").assetToAppReleaseInfo(false, "", "v3.26.1").appVariant
        )
        assertEquals(
            AppVariant.BETA_RELEASES,
            asset("shimmer-3.26.1-releaseS.apk").assetToAppReleaseInfo(false, "", "v3.26.1").appVariant
        )
        // 普通资产名里带 release 不能被当成内测渠道
        assertEquals(
            AppVariant.OFFICIAL,
            asset("shimmer-arm64-v8a_app_3.26.1_100.apk").assetToAppReleaseInfo(false, "", "v3.26.1").appVariant
        )
    }

    @Test
    fun `非 apk 或未上传完成的资产不参与更新`() {
        assertTrue(asset("shimmer-app_3.26.1_100.apk").isValid)
        assertFalse(asset("checksums.txt", contentType = "text/plain").isValid)
        assertFalse(asset("shimmer-app_3.26.1_100.apk", state = "starter").isValid)
    }

    @Test
    fun `GithubRelease 转列表时过滤无效资产`() {
        val release = GithubRelease(
            assets = listOf(
                asset("shimmer-arm64-v8a_app_3.26.12221226_29965220.apk"),
                asset("shimmer-arm64-v8a_app_3.26.12221226_29965220.apk.sha256", contentType = "text/plain"),
                asset("shimmer-armeabi-v7a_app_3.26.12221226_29965220.apk")
            ),
            body = "更新说明",
            isPreRelease = false,
            tagName = "shimmer-v3.26.12221226"
        )
        val list = release.gitReleaseToAppReleaseInfo()
        assertEquals(2, list.size)
        assertTrue(list.all { it.versionCode == 29965220L })
        assertTrue(list.all { it.versionName == "3.26.12221226" })
        assertTrue(list.all { it.note == "更新说明" })
    }

    @Test
    fun `解析不出版本时退回 release tag`() {
        val info = asset("app-app-release.apk").assetToAppReleaseInfo(true, "", "v3.26.12221226")
        // tag 的 v 前缀会被去掉，和版本名统一格式
        assertEquals("3.26.12221226", info.versionName)
        assertEquals(0L, info.versionCode)
    }

    @Test
    fun `ABI 识别优先匹配 x86_64 而不是 x86`() {
        fun info(name: String) = asset(name).assetToAppReleaseInfo(false, "")
        assertEquals("arm64-v8a", info("shimmer-arm64-v8a_app_3.26.1_100.apk").abi)
        assertEquals("armeabi-v7a", info("shimmer-armeabi-v7a_app_3.26.1_100.apk").abi)
        assertEquals("x86_64", info("shimmer-x86_64_app_3.26.1_100.apk").abi)
        assertNull(info("shimmer_3.26.1_100.apk").abi)
    }
}
