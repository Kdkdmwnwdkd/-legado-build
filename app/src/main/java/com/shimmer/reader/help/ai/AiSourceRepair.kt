package com.shimmer.reader.help.ai

import android.content.Context
import android.content.Intent
import com.shimmer.reader.data.entities.BookSource
import com.shimmer.reader.ui.main.ai.AiAgentMode
import com.shimmer.reader.ui.main.ai.AiChatActivity

/**
 * 「让 AI 去修这个书源」。
 *
 * 工具链本来就有：读书源、抓网页、改规则、调试、落库。缺的是一个入口——
 * 用户在校验结果里看到某个源挂了，还得自己跑到 AI 对话里把书名、地址、报错讲一遍。
 * 这里把这几样拼成一段任务描述，直接开会话自动发出去，AI 按固定流程自己跑。
 */
object AiSourceRepair {

    fun launch(context: Context, source: BookSource, failure: String? = null) {
        // 单源修复是独立任务，清掉可能残留的批量队列，免得 apply 时被带偏
        AiSourceRepairQueue.clear()
        context.startActivity(Intent(context, AiChatActivity::class.java).apply {
            putExtra(AiChatActivity.EXTRA_INITIAL_PROMPT, buildPrompt(source, failure))
            // 修复是干活的流程，必须带工具。用户可能正停在纯聊天模式，
            // 这里临时切到普通模式，且不覆盖用户自己的全局选择。
            putExtra(AiChatActivity.EXTRA_AGENT_MODE, AiAgentMode.NORMAL.id)
            // 工具收敛到修复闭环，避免用户关掉其中某个导致流程断裂，也减少 schema 噪音。
            putExtra(AiChatActivity.EXTRA_TOOL_PRESET, AiChatActivity.TOOL_PRESET_SOURCE_REPAIR)
        })
    }

    /**
     * 批量修复：一次把校验失败的源都排上队。
     *
     * 关键是不把 N 个源一起塞进上下文——那样既撑爆上下文，模型也会串台。
     * 这里只发第一个，后面每个靠 `apply` 的返回值接力。
     *
     * 用目标模式（Goal）而不是普通模式：批量必然超过普通模式的轮次上限，
     * 中途被截断会留下一半修好一半没动的烂摊子。
     */
    fun launchBatch(context: Context, targets: List<Pair<BookSource, String?>>) {
        val pending = targets.map { (source, failure) ->
            AiSourceRepairQueue.Pending(
                url = source.bookSourceUrl,
                name = source.bookSourceName,
                failure = failure.orEmpty()
            )
        }
        val first = AiSourceRepairQueue.start(pending) ?: return
        context.startActivity(Intent(context, AiChatActivity::class.java).apply {
            putExtra(AiChatActivity.EXTRA_INITIAL_PROMPT, buildBatchPrompt(first, pending.size))
            putExtra(AiChatActivity.EXTRA_AGENT_MODE, AiAgentMode.GOAL.id)
            putExtra(AiChatActivity.EXTRA_TOOL_PRESET, AiChatActivity.TOOL_PRESET_SOURCE_REPAIR)
        })
    }

    /**
     * 任务描述写得越死，AI 越不会乱改。
     *
     * 重点是让它先看页面再动手，一次只改一处、改完立刻验证——书源规则之间互相牵连，
     * 一口气重写整个 ruleSearch 通常只会把还能用的部分也弄坏。
     *
     * 第一句必须写清「先把源导出成工作区文件」：改规则、调试、落库这几个工具吃的都是
     * 工作区里的**文件路径**，而 get_book_source 只把 JSON 读进上下文、不落盘。
     * 少了这一步，AI 会拿着内存里的 JSON 找不到能改的地方，绕一圈再回来问。
     */
    fun buildPrompt(source: BookSource, failure: String?): String = buildString {
        appendLine("帮我修一下这个书源，直接动手，不用先问我。")
        appendLine()
        appendHead(source.bookSourceName, source.bookSourceUrl, failure)
        appendLine()
        appendLine("按这个顺序做：")
        appendRepairSteps()
        appendLine()
        append("最后用几句话说明：改了哪几处、每处的调试结果、现在是修好了还是仍有问题（卡在哪一步）。")
    }

    /**
     * 批量修复的第一条消息。
     *
     * 只给队首那个源，其余靠 `apply` 返回值里的 `nextRepairSource` 接力；
     * 如果这里把所有源都列出来，模型很容易一次改多个、或者改到一半忘了自己在第几个。
     */
    fun buildBatchPrompt(first: AiSourceRepairQueue.Pending, total: Int): String = buildString {
        appendLine("帮我把这批书源逐个修好，直接动手，不用先问我。")
        appendLine()
        appendLine("这一批共 $total 个，现在先修第 1 个：")
        appendHead(first.name, first.url, first.failure.ifBlank { null })
        appendLine()
        appendLine("每个源都按同一套流程做：")
        appendRepairSteps()
        appendLine()
        appendLine("修完一个源、workspace_apply_book_source 返回之后，如果返回值里带 nextRepairSource，")
        appendLine("就接着修它，照同样的流程再来一遍；中间不要停下来汇报，直到 nextRepairSource 为空。")
        appendLine("某个源确实修不好时，调用 workspace_skip_repair_source 跳过它，再继续下一个；")
        appendLine("不要在一个源上反复超过 8 次调试。")
        appendLine()
        append("全部结束后，用表格汇总每个源：改了什么、结果如何（修好 / 跳过 / 仍失败）。")
    }

    private fun StringBuilder.appendHead(name: String, url: String, failure: String?) {
        appendLine("书源：$name")
        appendLine("地址：$url")
        if (!failure.isNullOrBlank()) {
            appendLine("最近一次校验的报错：$failure")
        }
    }

    private fun StringBuilder.appendRepairSteps() {
        appendLine("1. 先调 workspace_import_book_source，bookSourceUrl 填上面那个地址，把源导出到工作区，记下返回的 path。后面改规则、调试、落库全部用这个 path 对应的文件。")
        appendLine("2. 用 workspace_read_file 读这个 JSON，看清 searchUrl、ruleSearch 和 checkKeyWord。")
        appendLine("3. 用 fetch_source_html 抓一次搜索页（关键词优先用 checkKeyWord，没有就挑书名或作者里最独特的一个词），看站点现在返回什么：路径变了、结构变了，还是上了验证或跳转。")
        appendLine("4. 对照 HTML 找出真正坏掉的那一处，能用 workspace_replace_text 就别整段重写；一次只改一处。")
        appendLine("5. 每改一处就用 workspace_debug_book_source（path 填那个文件，key 填搜索关键词）验证，搜索、详情、目录、正文依次过，哪步不过回去改哪步。")
        appendLine("6. 调试通过后不要再动文件。落库会校验「文件内容和通过调试的版本一致」，改完没重调会被直接拒绝；确认无误再调 workspace_apply_book_source。")
        appendLine("7. 同一处连续两次改不好就停下来，别接着猜选择器：说明卡在哪一步、日志里最关键的两三行、你怀疑的原因。")
        appendLine("8. 不要为了让它通过而删空规则、跳过校验，或把 ruleSearch 改成常量。规则被删掉，用户拿到的是看着能跑、实际什么都搜不到的源。")
        appendLine("9. 站点整个没了（域名失效、要登录、整站变空壳）就停手直说，不要猜选择器，也不要把别的书源的规则套过来。")
        appendLine("10. 整个过程最多调试 8 次；超过还不过就按第 7 条停手报告，不要无限重试。")
    }
}
