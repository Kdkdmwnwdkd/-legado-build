package com.shimmer.reader.ui.main.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class AiAgentModeTest {

    @Test
    fun chatModeSurvivesPersistenceRoundTrip() {
        // 模式是以字符串存进 SharedPreferences 的，id 写错会导致重启后退回默认值。
        assertEquals(AiAgentMode.CHAT, AiAgentMode.fromId("chat"))
        assertEquals(AiAgentMode.NORMAL, AiAgentMode.fromId("normal"))
        assertEquals(AiAgentMode.GOAL, AiAgentMode.fromId("goal"))
        assertEquals(AiAgentMode.PLAN, AiAgentMode.fromId("plan"))
    }

    @Test
    fun unknownOrMissingValueFallsBackToNormal() {
        // 老版本没有 chat 这个值，读到未知 id 必须退回工作模式，而不是停留在某个半截状态。
        assertEquals(AiAgentMode.NORMAL, AiAgentMode.fromId(null))
        assertEquals(AiAgentMode.NORMAL, AiAgentMode.fromId(""))
        assertEquals(AiAgentMode.NORMAL, AiAgentMode.fromId("chat-only"))
    }

    @Test
    fun everyModeHasDistinctId() {
        val ids = AiAgentMode.entries.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
    }
}
