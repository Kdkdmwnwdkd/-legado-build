package com.shimmer.reader.ui.about

import com.shimmer.reader.constant.PreferKey
import com.shimmer.reader.data.appDb
import com.shimmer.reader.data.entities.Book
import com.shimmer.reader.data.entities.ReadRecordShow
import com.shimmer.reader.utils.GSON
import com.shimmer.reader.utils.getPrefString
import com.shimmer.reader.utils.putPrefString
import com.shimmer.reader.utils.fromJsonArray
import com.shimmer.reader.utils.fromJsonObject
import com.shimmer.reader.receiver.ReadGoalWidgetProvider
import com.shimmer.reader.receiver.ReadRankWidgetProvider
import splitties.init.appCtx

data class ReadRecentVisualSnapshot(
    val bookUrl: String,
    val name: String,
    val author: String = "",
    val coverUrl: String? = null,
    val customCoverUrl: String? = null,
    val lastRead: Long = System.currentTimeMillis()
) {
    fun displayCover(): String? = if (customCoverUrl.isNullOrBlank()) coverUrl else customCoverUrl
}

data class ReadRecentVisualItem(
    val snapshot: ReadRecentVisualSnapshot,
    val book: Book?
)

data class ReadRecordGoalConfig(
    val userName: String? = null,
    val avatar: String? = null,
    val dailyGoalMinutes: Int = 120
)

data class ReadRecordRankItem(
    val book: Book?,
    val snapshot: ReadRecentVisualSnapshot?,
    val displayName: String,
    val displayAuthor: String,
    val readTime: Long
)

object ReadRecordWidgetStore {

    private const val MAX_SNAPSHOTS = 24

    fun updateRecentSnapshot(book: Book, lastRead: Long) {
        val current = loadRecentSnapshots().toMutableList()
        current.removeAll { it.sameBook(book.name, book.author) || it.bookUrl == book.bookUrl }
        current.add(
            0,
            ReadRecentVisualSnapshot(
                bookUrl = book.bookUrl,
                name = book.name,
                author = book.author,
                coverUrl = book.coverUrl,
                customCoverUrl = book.customCoverUrl,
                lastRead = lastRead
            )
        )
        saveRecentSnapshots(current.take(MAX_SNAPSHOTS))
        updateAllWidgets()
    }

    fun loadRecentSnapshots(): List<ReadRecentVisualSnapshot> {
        val raw = appCtx.getPrefString(PreferKey.readRecordRecentSnapshots).orEmpty()
        if (raw.isBlank()) return emptyList()
        return GSON.fromJsonArray<ReadRecentVisualSnapshot>(raw).getOrDefault(emptyList())
            .map { it.sanitized() }
            .filter { it.bookUrl.isNotBlank() || it.name.isNotBlank() }
    }

    /**
     * Gson 用 Unsafe 创建对象，JSON 里缺字段时非空 String 也会是 null，
     * 旧版本残留或损坏的数据直接使用会空指针，这里统一兜底。
     */
    private fun ReadRecentVisualSnapshot.sanitized(): ReadRecentVisualSnapshot {
        return ReadRecentVisualSnapshot(
            bookUrl = bookUrl.orEmpty(),
            name = name.orEmpty(),
            author = author.orEmpty(),
            coverUrl = coverUrl,
            customCoverUrl = customCoverUrl,
            lastRead = lastRead
        )
    }

    private fun saveRecentSnapshots(items: List<ReadRecentVisualSnapshot>) {
        appCtx.putPrefString(PreferKey.readRecordRecentSnapshots, GSON.toJson(items))
    }

    fun removeRecentSnapshot(bookUrl: String) {
        val current = loadRecentSnapshots()
            .filterNot { it.bookUrl == bookUrl }
        saveRecentSnapshots(current)
        updateAllWidgets()
    }

    fun removeRecentSnapshot(book: Book) {
        val current = loadRecentSnapshots()
            .filterNot { it.sameBook(book.name, book.author) || it.bookUrl == book.bookUrl }
        saveRecentSnapshots(current)
        updateAllWidgets()
    }

    fun clearRecentSnapshots() {
        saveRecentSnapshots(emptyList())
        updateAllWidgets()
    }

    fun loadRecentVisualItems(limit: Int): List<ReadRecentVisualItem> {
        val snapshots = loadRecentSnapshots()
            .sortedByDescending { it.lastRead }
            .distinctBy { it.identityKey() }
            .take(limit)
        val booksByUrl = loadDisplayInfosByUrls(snapshots.map { it.bookUrl })
            .associateBy { it.bookUrl }
        return snapshots
            .map { ReadRecentVisualItem(it, booksByUrl[it.bookUrl]?.toBook()) }
    }

    fun loadGoalConfig(): ReadRecordGoalConfig {
        val raw = appCtx.getPrefString(PreferKey.readRecordGoalConfig).orEmpty()
        if (raw.isBlank()) return ReadRecordGoalConfig()
        return GSON.fromJsonObject<ReadRecordGoalConfig>(raw).getOrDefault(ReadRecordGoalConfig())
    }

    fun saveGoalConfig(config: ReadRecordGoalConfig) {
        appCtx.putPrefString(PreferKey.readRecordGoalConfig, GSON.toJson(config))
        updateAllWidgets()
    }

    fun buildRankItems(limit: Int? = null): List<ReadRecordRankItem> {
        val readRecords = appDb.readRecordDao.allShow.sortedByDescending { it.readTime }
        val booksByName = loadLatestDisplayInfosByNames(readRecords.map { it.bookName })
            .groupBy { it.name }
            .mapValues { entry -> entry.value.maxByOrNull { it.durChapterTime } }
        val snapshotsByName = loadRecentSnapshots()
            .sortedByDescending { it.lastRead }
            .associateBy { it.name }
        val result = readRecords.map { record: ReadRecordShow ->
            val book = booksByName[record.bookName]
            val snapshot = snapshotsByName[record.bookName]
            ReadRecordRankItem(
                book = book?.toBook(),
                snapshot = snapshot,
                displayName = record.bookName,
                displayAuthor = book?.author ?: snapshot?.author.orEmpty(),
                readTime = record.readTime
            )
        }
        return if (limit != null) result.take(limit) else result
    }

    private const val SQLITE_IN_CHUNK_SIZE = 500

    private fun loadDisplayInfosByUrls(bookUrls: List<String>) = bookUrls
        .filter { it.isNotBlank() }
        .distinct()
        .chunked(SQLITE_IN_CHUNK_SIZE)
        .flatMap { appDb.bookDao.getDisplayInfosByUrls(it) }

    private fun loadLatestDisplayInfosByNames(names: List<String>) = names
        .filter { it.isNotBlank() }
        .distinct()
        .chunked(SQLITE_IN_CHUNK_SIZE)
        .flatMap { appDb.bookDao.getLatestDisplayInfosByNames(it) }

    private fun ReadRecentVisualSnapshot.identityKey(): String {
        val normalizedName = name.orEmpty().trim()
        val normalizedAuthor = author.orEmpty().trim()
        return if (normalizedName.isNotEmpty()) {
            "$normalizedName\n$normalizedAuthor"
        } else {
            bookUrl
        }
    }

    private fun ReadRecentVisualSnapshot.sameBook(name: String, author: String?): Boolean {
        val normalizedName = name.trim()
        if (normalizedName.isEmpty()) return false
        return this.name.orEmpty().trim() == normalizedName &&
            this.author.orEmpty().trim() == author.orEmpty().trim()
    }

    private fun updateAllWidgets() {
        ReadGoalWidgetProvider.updateAll(appCtx, force = true)
        ReadRankWidgetProvider.updateAll(appCtx, force = true)
    }
}
