package com.shimmer.reader.model

import android.content.Context
import com.shimmer.reader.R
import com.shimmer.reader.constant.IntentAction
import com.shimmer.reader.data.entities.BookSourcePart
import com.shimmer.reader.help.CacheManager
import com.shimmer.reader.help.IntentData
import com.shimmer.reader.service.CheckSourceService
import com.shimmer.reader.utils.startService
import splitties.init.appCtx

object CheckSource {
    var keyword = "我的"

    //校验设置
    var timeout = CacheManager.getLong("checkSourceTimeout") ?: 180000L
    var threadCount = CacheManager.getInt("checkSourceThreadCount") ?: 16
    var quickMode = CacheManager.get("checkSourceQuickMode")?.toBoolean() ?: false
    var wSourceComment = CacheManager.get("wSourceComment")?.toBoolean() ?: true
    var checkDomain = CacheManager.get("checkDomain")?.toBoolean() ?: false
    var checkSearch = CacheManager.get("checkSearch")?.toBoolean() ?: true
    var checkDiscovery = CacheManager.get("checkDiscovery")?.toBoolean() ?: true
    var checkInfo = CacheManager.get("checkInfo")?.toBoolean() ?: true
    var checkCategory = CacheManager.get("checkCategory")?.toBoolean() ?: true
    var checkContent = CacheManager.get("checkContent")?.toBoolean() ?: true
    val summary get() = upSummary()

    fun start(context: Context, sources: List<BookSourcePart>) {
        val selectedIds = sources.map {
            it.bookSourceUrl
        }
        IntentData.put("checkSourceSelectedIds", selectedIds)
        context.startService<CheckSourceService> {
            action = IntentAction.start
        }
    }

    fun stop(context: Context) {
        context.startService<CheckSourceService> {
            action = IntentAction.stop
        }
    }

    /**
     * 修复落库后的单源复检。
     *
     * 只更新这一条结论，不重开整轮：用户可能在进度页上还留着上一整批的结果，
     * 为了确认一个源把整页清空重跑，代价太大。
     */
    fun recheck(context: Context, origin: String) {
        if (origin.isBlank()) return
        IntentData.put("checkSourceRecheckOrigin", origin)
        // 复检是附带的确认，起不来就算了：后台启动服务的限制、进程正在退出都可能抛异常，
        // 不该因为一次复检把已经成功的落库变成崩溃
        runCatching {
            context.startService<CheckSourceService> {
                action = IntentAction.checkSourceRecheck
            }
        }
    }

    fun resume(context: Context) {
        context.startService<CheckSourceService> {
            action = IntentAction.resume
        }
    }

    fun putConfig() {
        CacheManager.put("checkSourceTimeout", timeout)
        CacheManager.put("checkSourceThreadCount", normalizedThreadCount())
        CacheManager.put("checkSourceQuickMode", quickMode)
        CacheManager.put("wSourceComment", wSourceComment)
        CacheManager.put("checkDomain", checkDomain)
        CacheManager.put("checkSearch", checkSearch)
        CacheManager.put("checkDiscovery", checkDiscovery)
        CacheManager.put("checkInfo", checkInfo)
        CacheManager.put("checkCategory", checkCategory)
        CacheManager.put("checkContent", checkContent)
    }

    fun normalizedThreadCount(): Int {
        return threadCount.coerceIn(1, 64)
    }

    fun shouldCheckInfo(): Boolean {
        return checkInfo
    }

    fun shouldCheckCategory(): Boolean {
        return checkCategory
    }

    fun shouldCheckContent(): Boolean {
        return checkContent
    }

    private fun upSummary(): String {
        var checkItem = ""
        if (checkDomain) checkItem = "$checkItem ${appCtx.getString(R.string.domain)}"
        if (checkSearch) checkItem = "$checkItem ${appCtx.getString(R.string.search)}"
        if (checkDiscovery) checkItem = "$checkItem ${appCtx.getString(R.string.discovery)}"
        if (shouldCheckInfo()) checkItem = "$checkItem ${appCtx.getString(R.string.source_tab_info)}"
        if (shouldCheckCategory()) checkItem = "$checkItem ${appCtx.getString(R.string.chapter_list)}"
        if (shouldCheckContent()) checkItem = "$checkItem ${appCtx.getString(R.string.main_body)}"
        return appCtx.getString(
            R.string.check_source_config_summary_ext,
            (timeout / 1000).toString(),
            normalizedThreadCount().toString(),
            if (quickMode) appCtx.getString(R.string.check_source_mode_quick)
            else appCtx.getString(R.string.check_source_mode_manual),
            checkItem
        )
    }
}
