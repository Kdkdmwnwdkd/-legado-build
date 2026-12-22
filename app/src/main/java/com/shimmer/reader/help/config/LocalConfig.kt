package com.shimmer.reader.help.config

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.shimmer.reader.utils.putBoolean
import com.shimmer.reader.utils.putInt
import com.shimmer.reader.utils.putLong
import com.shimmer.reader.utils.putString
import com.shimmer.reader.utils.remove
import splitties.init.appCtx

@Suppress("ConstPropertyName")
object LocalConfig : SharedPreferences
by appCtx.getSharedPreferences("local", Context.MODE_PRIVATE) {

    private const val versionCodeKey = "appVersionCode"

    // 旧版本或异常写入可能在同一个键上留下不同类型（如 int 存进布尔键），
    // 直接 get 会抛 ClassCastException。这里统一兜底：读失败时按 all 里的原始值做一次宽松转换。
    private fun readBoolean(key: String, def: Boolean = false): Boolean {
        return runCatching { getBoolean(key, def) }.getOrElse {
            when (val raw = runCatching { all?.get(key) }.getOrNull()) {
                is String -> raw.toBooleanStrictOrNull() ?: def
                is Number -> raw.toInt() != 0
                else -> def
            }.also { value ->
                if (value != def) runCatching { edit { putBoolean(key, value) } }
            }
        }
    }

    private fun readInt(key: String, def: Int = 0): Int {
        return runCatching { getInt(key, def) }.getOrElse {
            when (val raw = runCatching { all?.get(key) }.getOrNull()) {
                is Number -> raw.toInt()
                is String -> raw.toIntOrNull() ?: def
                is Boolean -> if (raw) 1 else 0
                else -> def
            }.also { value ->
                if (value != def) runCatching { edit { putInt(key, value) } }
            }
        }
    }

    private fun readLong(key: String, def: Long = 0): Long {
        return runCatching { getLong(key, def) }.getOrElse {
            when (val raw = runCatching { all?.get(key) }.getOrNull()) {
                is Number -> raw.toLong()
                is String -> raw.toLongOrNull() ?: def
                else -> def
            }.also { value ->
                if (value != def) runCatching { edit { putLong(key, value) } }
            }
        }
    }

    private fun readString(key: String, def: String? = null): String? {
        return runCatching { getString(key, def) }.getOrElse {
            runCatching { all?.get(key)?.toString() }.getOrNull() ?: def
        }
    }

    /**
     * 本地密码,用来对需要备份的敏感信息加密,如 webdav 配置等
     */
    var password: String?
        get() = readString("password")
        set(value) {
            if (value != null) {
                putString("password", value)
            } else {
                remove("password")
            }
        }

    var lastBackup: Long
        get() = readLong("lastBackup")
        set(value) {
            putLong("lastBackup", value)
        }

    var privacyPolicyOk: Boolean
        get() = readBoolean("privacyPolicyOk")
        set(value) {
            putBoolean("privacyPolicyOk", value)
        }

    val readHelpVersionIsLast: Boolean
        get() = isLastVersion(1, "readHelpVersion", "firstRead")

    val backupHelpVersionIsLast: Boolean
        get() = isLastVersion(1, "backupHelpVersion", "firstBackup")

    val readMenuHelpVersionIsLast: Boolean
        get() = isLastVersion(1, "readMenuHelpVersion", "firstReadMenu")

    val bookSourcesHelpVersionIsLast: Boolean
        get() = isLastVersion(1, "bookSourceHelpVersion", "firstOpenBookSources")

    val webDavBookHelpVersionIsLast: Boolean
        get() = isLastVersion(1, "webDavBookHelpVersion", "firstOpenWebDavBook")

    val ruleHelpVersionIsLast: Boolean
        get() = isLastVersion(1, "ruleHelpVersion")

    val needUpHttpTTS: Boolean
        get() = !isLastVersion(6, "httpTtsVersion")

    val needUpTxtTocRule: Boolean
        get() = !isLastVersion(3, "txtTocRuleVersion")

    val needUpRssSources: Boolean
        get() = !isLastVersion(6, "rssSourceVersion")

    val needUpDictRule: Boolean
        get() = !isLastVersion(2, "needUpDictRule")

    var versionCode
        get() = readLong(versionCodeKey)
        set(value) {
            edit { putLong(versionCodeKey, value) }
        }
    var lastCheckUpdate: Long
        get() = readLong("lastCheckUpdate")
        set(value) {
            putLong("lastCheckUpdate", value)
        }

    val isFirstOpenApp: Boolean
        get() {
            val value = readBoolean("firstOpen", true)
            if (value) {
                edit { putBoolean("firstOpen", false) }
            }
            return value
        }

    @Suppress("SameParameterValue")
    private fun isLastVersion(
        lastVersion: Int,
        versionKey: String,
        firstOpenKey: String? = null
    ): Boolean {
        var version = readInt(versionKey)
        if (version == 0 && firstOpenKey != null) {
            if (!readBoolean(firstOpenKey, true)) {
                version = 1
            }
        }
        if (version < lastVersion) {
            edit { putInt(versionKey, lastVersion) }
            return false
        }
        return true
    }

    var bookInfoDeleteAlert: Boolean
        get() = readBoolean("bookInfoDeleteAlert", true)
        set(value) {
            putBoolean("bookInfoDeleteAlert", value)
        }

    var deleteBookOriginal: Boolean
        get() = readBoolean("deleteBookOriginal")
        set(value) {
            putBoolean("deleteBookOriginal", value)
        }

    /** Last interval used by the per-book scheduled update dialog. */
    var bookAutoTaskIntervalHours: Int
        get() = readInt("bookAutoTaskIntervalHours", 1)
        set(value) {
            putInt("bookAutoTaskIntervalHours", value)
        }

    var appCrash: Boolean
        get() = readBoolean("appCrash")
        set(value) {
            putBoolean("appCrash", value)
        }

}
