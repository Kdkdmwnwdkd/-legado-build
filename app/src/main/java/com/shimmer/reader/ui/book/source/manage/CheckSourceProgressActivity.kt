package com.shimmer.reader.ui.book.source.manage

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewbinding.ViewBinding
import com.shimmer.reader.R
import com.shimmer.reader.base.BaseActivity
import com.shimmer.reader.data.appDb
import com.shimmer.reader.help.ai.AiSourceRepair
import com.shimmer.reader.lib.dialogs.alert
import com.shimmer.reader.model.CheckSource
import com.shimmer.reader.model.CheckItemStatus
import com.shimmer.reader.model.CheckRunStatus
import com.shimmer.reader.model.CheckSourceRunStore
import com.shimmer.reader.ui.book.character.SimpleViewBinding
import com.shimmer.reader.ui.book.source.manage.compose.CheckSourceProgressScreen
import com.shimmer.reader.utils.keepScreenOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书源校验的实时进度与逐条结果。
 *
 * 校验本体仍然跑在 [com.shimmer.reader.service.CheckSourceService] 里，这个页面只订阅
 * [CheckSourceRunStore]，不参与取数，也不改任何判定。
 */
class CheckSourceProgressActivity : BaseActivity<ViewBinding>(
    fullScreen = false,
    imageBg = false
) {

    private lateinit var composeView: ComposeView

    override val binding: ViewBinding by lazy {
        composeView = ComposeView(this)
        SimpleViewBinding(composeView)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        composeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        composeView.setContent {
            val run by CheckSourceRunStore.state.collectAsState()
            CheckSourceProgressScreen(
                run = run,
                onBack = ::finish,
                onCancel = { CheckSource.stop(this) },
                onOpenManage = ::openManage,
                onRepair = ::confirmRepair,
                onRepairAll = ::confirmRepairAll
            )
        }
        // 校验要跑十几分钟，中途息屏会让后台任务被判成空闲，跑完之前先亮着
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CheckSourceRunStore.state.collect {
                    keepScreenOn(it.status == CheckRunStatus.RUNNING)
                }
            }
        }
    }

    /** 从通知直接进来时，返回键会掉到桌面，这里给个明确的去处。 */
    private fun openManage() {
        startActivity(Intent(this, BookSourceActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }

    /**
     * 校验失败的那一条可以直接交给 AI 修。
     *
     * 报错原文一并带过去，省得 AI 再自己跑一遍校验才知道坏在哪。
     */
    private fun confirmRepair(origin: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val source = appDb.bookSourceDao.getBookSource(origin) ?: return@launch
            val reason = CheckSourceRunStore.state.value.items
                .firstOrNull { it.origin == origin }?.reason
            withContext(Dispatchers.Main) {
                alert(
                    title = getString(R.string.ai_repair_source),
                    message = getString(R.string.ai_repair_confirm, source.bookSourceName)
                ) {
                    okButton {
                        AiSourceRepair.launch(this@CheckSourceProgressActivity, source, reason)
                    }
                    cancelButton()
                }
            }
        }
    }

    /**
     * 批量修复：这一轮挂掉的源一起排队。
     *
     * 只把失败项交给 AI，已通过的不重复跑——重跑既费额度，也可能把刚通过的源再折腾一遍。
     */
    private fun confirmRepairAll() {
        val failed = CheckSourceRunStore.state.value.items
            .filter { it.status == CheckItemStatus.FAILED }
        if (failed.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val targets = failed.mapNotNull { item ->
                appDb.bookSourceDao.getBookSource(item.origin)?.let { it to item.reason }
            }
            withContext(Dispatchers.Main) {
                if (targets.isEmpty()) return@withContext
                alert(
                    title = getString(R.string.ai_repair_source),
                    message = getString(R.string.ai_repair_all_confirm, targets.size)
                ) {
                    okButton {
                        AiSourceRepair.launchBatch(this@CheckSourceProgressActivity, targets)
                    }
                    cancelButton()
                }
            }
        }
    }
}
