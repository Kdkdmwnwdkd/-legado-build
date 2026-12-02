package com.shimmer.reader.ui.main.ai

import androidx.annotation.Keep
import java.util.UUID

@Keep
enum class AiAgentMode(val id: String) {
    /**
     * 纯聊天：不向模型暴露任何工具，也不注入执行计划。
     *
     * 和普通模式的区别不是「工具少一点」，而是一个都不给。模型即使幻觉出工具调用，
     * 因为 tools 为空、toolMap 查不到，也会被 AiToolExecutor 直接拒掉。
     */
    CHAT("chat"),
    NORMAL("normal"),
    GOAL("goal"),
    PLAN("plan");

    companion object {
        fun fromId(id: String?): AiAgentMode {
            return entries.firstOrNull { it.id == id } ?: NORMAL
        }
    }
}

@Keep
data class AiChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: Role,
    val content: String,
    val pending: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val kind: Kind? = Kind.TEXT,
    val statusName: String? = null,
    val statusStage: String? = null,
    val statusSuccess: Boolean = true,
    val statusLabel: String? = null,
    val statusDetail: String? = null,
    val statusKey: String? = null,
    val collapsed: Boolean = false,
    val updatedAt: Long = createdAt,
    val variantGroupId: String? = null,
    val variantIndex: Int = 0,
    val variantSelected: Boolean = true
) {
    @Keep
    enum class Role {
        USER,
        ASSISTANT
    }

    @Keep
    enum class Kind {
        TEXT,
        STATUS,
        THINKING,
        TOOL
    }
}

@Keep
data class AiChatSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val companionId: String = AiChatCompanionConfig.DEFAULT_COMPANION_ID,
    val updatedAt: Long = System.currentTimeMillis(),
    val messages: List<AiChatMessage> = emptyList(),
    val contextSummary: AiContextSummary? = null
)

@Keep
class AiChatException(
    override val message: String,
    val debugLog: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)
