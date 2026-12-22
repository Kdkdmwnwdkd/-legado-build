package com.shimmer.reader

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.shimmer.reader.help.book.BookRemarkEntry
import com.shimmer.reader.help.config.AdvancedTitleConfig
import com.shimmer.reader.help.storage.RestoreJournal
import com.shimmer.reader.lib.cloud.S3Container
import com.shimmer.reader.ui.about.ReadRecentVisualSnapshot
import com.shimmer.reader.ui.about.ReadRecordGoalConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旧版本写入磁盘/偏好项的 JSON 使用原始字段名，新版本必须能够继续读取。
 *
 * 这些用例里的 JSON 键名一旦对不上（字段改名、误加 @SerializedName、忽略字段名），
 * 用户升级后就会读出一片默认值或 null。R8 混淆是否保留字段名由
 * .github/scripts/verify-r8-mapping.py 在发版前校验，这里锁定源字段名。
 */
class PersistedJsonCompatibilityTest {

    private val gson = Gson()

    @Test
    fun readRecentVisualSnapshot_legacyJson() {
        val json = """
            [
              {
                "bookUrl": "https://example.com/book/1",
                "name": "旧书",
                "author": "旧作者",
                "coverUrl": "https://example.com/cover.jpg",
                "customCoverUrl": null,
                "lastRead": 1700000000000
              }
            ]
        """.trimIndent()
        val list: List<ReadRecentVisualSnapshot> =
            gson.fromJson(json, object : TypeToken<List<ReadRecentVisualSnapshot>>() {}.type)
        assertEquals(1, list.size)
        val item = list[0]
        assertEquals("https://example.com/book/1", item.bookUrl)
        assertEquals("旧书", item.name)
        assertEquals("旧作者", item.author)
        assertEquals("https://example.com/cover.jpg", item.coverUrl)
        assertEquals(1700000000000L, item.lastRead)
    }

    @Test
    fun readRecordGoalConfig_legacyJson() {
        val json = """{"userName":"读友","avatar":"a.png","dailyGoalMinutes":90}"""
        val config = gson.fromJson(json, ReadRecordGoalConfig::class.java)
        assertEquals("读友", config.userName)
        assertEquals("a.png", config.avatar)
        assertEquals(90, config.dailyGoalMinutes)
    }

    @Test
    fun s3Container_legacyJson() {
        val json = """
            {"id":"c1","name":"我的容器","endpoint":"https://s3.example.com","bucket":"books",
             "prefix":"shimmer","region":"us-east-1","pathStyle":true,"accessKey":"ak",
             "secretKey":"sk","sessionToken":null,"capacityMb":1024,"usedBytes":12,
             "lastRefreshTime":1700000000000,"isFull":false,"enabled":true}
        """.trimIndent()
        val container = gson.fromJson(json, S3Container::class.java)
        assertEquals("c1", container.id)
        assertEquals("我的容器", container.name)
        assertEquals("https://s3.example.com", container.endpoint)
        assertEquals("books", container.bucket)
        assertEquals("ak", container.accessKey)
        assertEquals("sk", container.secretKey)
        assertEquals(1024L, container.capacityMb)
        assertEquals(12L, container.usedBytes)
        assertTrue(container.enabled)
    }

    @Test
    fun restoreJournalState_legacyJson() {
        val json = """{"status":"running","generation":"g1","startedAt":1700000000000,"entries":[]}"""
        val state = gson.fromJson(json, RestoreJournal.State::class.java)
        assertEquals("running", state.status)
        assertEquals("g1", state.generation)
        assertEquals(1700000000000L, state.startedAt)
        assertTrue(state.entries.isEmpty())
    }

    @Test
    fun advancedTitleSplitRule_legacyJson() {
        val json = """{"mode":1,"delimiter":"-","regex":"(.+)"}"""
        val rule = gson.fromJson(json, AdvancedTitleConfig.SplitRule::class.java)
        assertEquals(1, rule.mode)
        assertEquals("-", rule.delimiter)
        assertEquals("(.+)", rule.regex)
    }

    @Test
    fun bookRemarkEntry_legacyJson() {
        val json = """[{"bookUrl":"u1","remark":"神作"}]"""
        val list: List<BookRemarkEntry> =
            gson.fromJson(json, object : TypeToken<List<BookRemarkEntry>>() {}.type)
        assertEquals(1, list.size)
        assertEquals("u1", list[0].bookUrl)
        assertEquals("神作", list[0].remark)
    }
}
