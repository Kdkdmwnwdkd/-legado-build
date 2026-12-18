package com.shimmer.reader.help.config

import android.os.Build
import com.airbnb.lottie.LottieCompositionFactory
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.shimmer.reader.R
import com.shimmer.reader.constant.PreferKey
import com.shimmer.reader.data.entities.Book
import com.shimmer.reader.utils.GSON
import com.shimmer.reader.utils.fromJsonObject
import com.shimmer.reader.utils.getPrefInt
import com.shimmer.reader.utils.getPrefString
import com.shimmer.reader.utils.putPrefInt
import com.shimmer.reader.utils.putPrefString
import com.shimmer.reader.utils.removePref
import org.json.JSONObject
import splitties.init.appCtx
import java.io.File
import java.io.StringReader

object AdvancedTitleConfig {

    const val TITLE_MODE_ADVANCED = 3
    const val SPLIT_DELIMITER = 0
    const val SPLIT_REGEX = 1
    const val LOTTIE_BLOCK_ROLE = "advanced_title_lottie"
    const val DEFAULT_HEIGHT_FACTOR = 55
    private const val BOOK_RULE_KEY = "advancedTitleRule"

    data class SplitRule(
        val mode: Int = SPLIT_DELIMITER,
        val delimiter: String = " ",
        val regex: String = DEFAULT_REGEX
    )

    data class Parts(
        val title: String,
        val s1: String,
        val s2: String
    )

    var globalRule: SplitRule
        get() = appCtx.getPrefString(PreferKey.advancedTitleConfig)
            ?.let { GSON.fromJsonObject<SplitRule>(it).getOrNull() }
            ?: SplitRule()
        set(value) {
            appCtx.putPrefString(PreferKey.advancedTitleConfig, GSON.toJson(value))
        }

    var lottieJson: String?
        get() {
            // Never serve multi-KB Lottie from prefs (open-book OOM poison).
            if (appCtx.getPrefString(PreferKey.advancedTitleLottieJson) != null) {
                appCtx.removePref(PreferKey.advancedTitleLottieJson)
            }
            return null
        }
        set(@Suppress("UNUSED_PARAMETER") value) {
            appCtx.removePref(PreferKey.advancedTitleLottieJson)
        }

    var lottiePath: String?
        get() = appCtx.getPrefString(PreferKey.advancedTitleLottiePath)
        set(value) {
            appCtx.putPrefString(PreferKey.advancedTitleLottiePath, value?.takeIf { it.isNotBlank() })
        }

    var heightFactor: Int
        get() = appCtx.getPrefInt(PreferKey.advancedTitleHeightFactor, DEFAULT_HEIGHT_FACTOR)
            .coerceIn(30, 120)
        set(value) {
            appCtx.putPrefInt(PreferKey.advancedTitleHeightFactor, value.coerceIn(30, 120))
        }

    fun bookRule(book: Book?): SplitRule? {
        val value = book?.getVariable(BOOK_RULE_KEY)?.takeIf { it.isNotBlank() } ?: return null
        return GSON.fromJsonObject<SplitRule>(value).getOrNull()
    }

    fun setBookRule(book: Book, rule: SplitRule?) {
        book.putVariable(BOOK_RULE_KEY, rule?.let { GSON.toJson(it) })
    }

    fun effectiveRule(book: Book?): SplitRule = bookRule(book) ?: globalRule

    fun split(title: String, book: Book? = null): Parts {
        val cleanTitle = title.trim()
        val rule = effectiveRule(book)
        return split(cleanTitle, rule)
    }

    fun split(title: String, rule: SplitRule): Parts {
        val cleanTitle = title.trim()
        return when (rule.mode) {
            SPLIT_REGEX -> splitByRegex(cleanTitle, rule.regex)
            else -> splitByDelimiter(cleanTitle, rule.delimiter)
        }
    }

    fun renderLottieJson(book: Book, title: String): String? {
        return renderLottieDocument(book, title)?.json
    }

    fun renderValidLottieJson(book: Book, title: String): String? {
        return renderValidLottieDocument(book, title)?.json
    }

    internal fun renderLottieDocument(book: Book, title: String): PreparedLottieTemplate? {
        val raw = rawTemplate() ?: return null
        val prepared = LottieDerivedResourceCache.prepare(raw)
        return prepared.copy(json = replaceVariables(prepared.json, book, title))
    }

    internal fun renderValidLottieDocument(book: Book, title: String): PreparedLottieTemplate? {
        val raw = rawTemplate() ?: return null
        val prepared = LottieDerivedResourceCache.prepare(raw)
        val rendered = prepared.copy(json = replaceVariables(prepared.json, book, title))
        if (rendered.json.isNotBlank() && hasRenderableLayers(rendered.json)) return rendered
        if (!prepared.derived) return null
        val original = replaceVariables(raw, book, title)
        return original.takeIf { it.isNotBlank() && hasRenderableLayers(it) }
            ?.let(::PreparedLottieTemplate)
    }

    fun isValidLottieJson(json: String): Boolean {
        return runCatching {
            val obj = JSONObject(json)
            obj.has("layers") &&
                obj.optJSONArray("layers") != null &&
                LottieCompositionFactory.fromJsonStringSync(
                    json,
                    null
                ).value != null
        }.getOrDefault(false)
    }

    fun hasRenderableLayers(json: String): Boolean {
        return runCatching {
            JsonReader(StringReader(json)).use { reader ->
                var hasLayer = false
                var allLayersAreObjects = true
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "layers") {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                                allLayersAreObjects = false
                            }
                            reader.skipValue()
                            hasLayer = true
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
                hasLayer && allLayersAreObjects && reader.peek() == JsonToken.END_DOCUMENT
            }
        }.getOrDefault(false)
    }

    fun preview(title: String, book: Book? = null): String {
        val parts = split(title, book)
        return appCtx.getString(
            R.string.advanced_title_preview_template,
            parts.s1.ifBlank { appCtx.getString(R.string.empty) },
            parts.s2.ifBlank { appCtx.getString(R.string.empty) }
        )
    }

    private fun splitByDelimiter(title: String, delimiter: String): Parts {
        val mark = delimiter.ifEmpty { " " }
        val index = if (mark.isBlank()) {
            title.indexOfFirst { it.isWhitespace() || it == '　' }
        } else {
            title.indexOf(mark)
        }
        if (index < 0) return splitByRegex(title, DEFAULT_REGEX)
        val end = if (mark.isBlank()) {
            var next = index
            while (next < title.length && (title[next].isWhitespace() || title[next] == '　')) next++
            next
        } else {
            index + mark.length
        }
        val s1 = title.substring(0, index).trim()
        val s2 = title.substring(end.coerceAtMost(title.length)).trim()
        return if (s1.isBlank() || s2.isBlank()) {
            Parts(title, "", title)
        } else {
            Parts(title, s1, s2)
        }
    }

    private fun splitByRegex(title: String, regex: String): Parts {
        val pattern = regex.ifBlank { DEFAULT_REGEX }
        val match = runCatching { Regex(pattern).find(title) }.getOrNull()
        if (match != null) {
            val groups = match.groups
            // 命名分组依赖 API 26 的 Matcher.start(String)，低版本直接走数字分组回退
            val namedGroups = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                groups as? MatchNamedGroupCollection
            } else {
                null
            }
            val namedS1 = runCatching { namedGroups?.get("s1")?.value }.getOrNull()
            val namedS2 = runCatching { namedGroups?.get("s2")?.value }.getOrNull()
            val s1 = (namedS1 ?: groups.getOrNull(1)?.value).orEmpty().trim()
            val s2 = (namedS2 ?: groups.getOrNull(2)?.value).orEmpty().trim()
            if (s1.isNotBlank() && s2.isNotBlank()) return Parts(title, s1, s2)
        }
        return Parts(title, "", title)
    }

    private fun MatchGroupCollection.getOrNull(index: Int): MatchGroup? {
        return if (index in 0 until size) get(index) else null
    }

    private fun replaceVariables(
        source: String,
        book: Book,
        title: String
    ): String {
        val parts = split(title, book)
        return replaceTemplateVariables(source, variables(book, parts))
    }

    private fun rawTemplate(): String? {
        return AdvancedTitlePackageManager.currentTemplate()
            ?: lottiePath?.takeIf { it.isNotBlank() }?.let { path ->
                runCatching { File(path).takeIf { it.isFile }?.readText() }.getOrNull()
            }
    }

    internal fun replaceTemplateVariables(
        source: String,
        variables: Map<String, String>
    ): String {
        return variables.entries.fold(source) { value, entry ->
            val replacement = GSON.toJson(entry.value).let { encoded ->
                if (encoded.length >= 2 && encoded.first() == '"' && encoded.last() == '"') {
                    encoded.substring(1, encoded.lastIndex)
                } else {
                    entry.value
                }
            }
            value
                .replace("\${${entry.key}}", replacement)
                .replace("{{${entry.key}}}", replacement)
        }
    }

    private fun variables(book: Book, parts: Parts): Map<String, String> {
        return mapOf(
            "title" to parts.title,
            "s1" to parts.s1,
            "s2" to parts.s2,
            "bookName" to book.name,
            "author" to book.author
        )
    }

    const val DEFAULT_REGEX = "^\\s*(第\\S+[章节回卷部篇集])\\s+(.+?)\\s*$"

}
