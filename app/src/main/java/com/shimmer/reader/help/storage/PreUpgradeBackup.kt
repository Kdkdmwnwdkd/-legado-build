package com.shimmer.reader.help.storage

import android.util.Log
import com.shimmer.reader.constant.AppConst
import com.shimmer.reader.data.AppDatabase
import com.shimmer.reader.help.config.LocalConfig
import splitties.init.appCtx
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 覆盖安装后的数据快照。
 *
 * 升级是数据最容易出问题的时刻（迁移、旧模型读不回、修复逻辑写错）。这里在数据库
 * 首次打开前把 legado.db 和 shared_prefs 原样复制到应用私有目录，保留最近 2 份，
 * 出问题时至少还有一份升级前的数据可以排查或回退。
 */
object PreUpgradeBackup {

    private const val TAG = "PreUpgradeBackup"
    private const val DIR_NAME = "preUpgradeBackup"
    private const val MAX_BACKUPS = 2

    @Synchronized
    fun backupIfNeeded(): File? {
        val currentCode = AppConst.appInfo.versionCode
        val lastCode = runCatching { LocalConfig.versionCode }.getOrDefault(0L)
        // 首次安装（没有旧版本号）或版本未变化时不需要备份
        if (lastCode <= 0L || lastCode >= currentCode) return null

        val root = File(appCtx.filesDir, DIR_NAME)
        val prefix = "v$currentCode-"
        if (root.listFiles()?.any { it.isDirectory && it.name.startsWith(prefix) } == true) {
            return null
        }

        val dbFile = appCtx.getDatabasePath(AppDatabase.DATABASE_NAME)
        val prefsDir = File(appCtx.applicationInfo.dataDir, "shared_prefs")
        if (!dbFile.exists() && !prefsDir.exists()) return null

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val target = File(root, "$prefix$stamp").apply { mkdirs() }
        var copied = 0
        runCatching {
            if (dbFile.exists()) {
                dbFile.copyTo(File(target, dbFile.name), overwrite = true)
                copied++
            }
            // WAL 模式下的未合并数据在 -wal 里，必须一起复制才完整
            listOf("-wal", "-shm").forEach { suffix ->
                val extra = File(dbFile.path + suffix)
                if (extra.exists()) extra.copyTo(File(target, extra.name), overwrite = true)
            }
            prefsDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".xml") }
                ?.forEach { file ->
                    file.copyTo(File(target, file.name), overwrite = true)
                    copied++
                }
            File(target, "info.txt").writeText(
                "from=$lastCode\nto=$currentCode\ntime=${System.currentTimeMillis()}\n"
            )
        }.onFailure {
            Log.e(TAG, "backup before upgrade failed", it)
        }
        if (copied == 0) {
            target.deleteRecursively()
            return null
        }
        Log.i(TAG, "pre-upgrade backup created: ${target.absolutePath} (files=$copied)")
        root.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedByDescending { it.name }
            ?.drop(MAX_BACKUPS)
            ?.forEach { it.deleteRecursively() }
        return target
    }
}
