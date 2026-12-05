package com.shimmer.reader.help.ai

/**
 * 「AI 批量修复书源」的待办队列。
 *
 * 批量修复不是把 N 个源一次性塞进上下文——那样上下文会撑爆，模型也会串台。
 * 这里只让模型手上同时有一个源：每修完一个，`apply` 的返回值里带上下一个，
 * 模型顺着往下走，直到队列空。
 *
 * 队列只在进程内，且 30 分钟自动失效：用户中途退出、隔天再来点单个修复时，
 * 不该被上一次残留的队列带偏。
 */
object AiSourceRepairQueue {

    data class Pending(
        val url: String,
        val name: String,
        val failure: String = ""
    )

    private const val TTL_MS = 30 * 60 * 1000L

    private val items = ArrayList<Pending>()
    private var cursor = 0
    private var startedAt = 0L

    /** 开一批新的，返回第一个待修项。 */
    @Synchronized
    fun start(pending: List<Pending>): Pending? {
        items.clear()
        items.addAll(pending.filter { it.url.isNotBlank() }.distinctBy { it.url })
        cursor = 0
        startedAt = System.currentTimeMillis()
        return items.getOrNull(0)
    }

    /** 当前是否有一批还在进行中。 */
    @Synchronized
    fun active(): Boolean {
        if (items.isEmpty()) return false
        if (System.currentTimeMillis() - startedAt > TTL_MS) {
            clearLocked()
            return false
        }
        return cursor < items.size
    }

    /**
     * 当前源处理完，取下一个。
     *
     * @param currentUrl 刚修完的源地址。传了就要求与队头一致，避免模型乱序调用
     *                   （比如回头又 apply 一次上一个源）把队列带偏；传 null 表示不校验。
     */
    @Synchronized
    fun advance(currentUrl: String?): Pending? {
        if (!active()) return null
        val current = items.getOrNull(cursor)
        if (currentUrl != null && current != null && current.url != currentUrl) return null
        cursor++
        return items.getOrNull(cursor)
    }

    /** 跳过当前源，不做地址校验。 */
    @Synchronized
    fun advanceAny(): Pending? {
        if (!active()) return null
        cursor++
        return items.getOrNull(cursor)
    }

    /** 当前源之后还剩几个。 */
    @Synchronized
    fun remaining(): Int {
        if (items.isEmpty()) return 0
        return (items.size - cursor - 1).coerceAtLeast(0)
    }

    @Synchronized
    fun clear() {
        clearLocked()
    }

    private fun clearLocked() {
        items.clear()
        cursor = 0
        startedAt = 0L
    }
}
