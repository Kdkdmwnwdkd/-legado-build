package com.shimmer.reader.help.storage

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.shimmer.reader.BuildConfig
import com.shimmer.reader.R
import com.shimmer.reader.constant.AppConst.androidId
import com.shimmer.reader.constant.AppLog
import com.shimmer.reader.constant.EventBus
import com.shimmer.reader.constant.PreferKey
import com.shimmer.reader.data.appDb
import com.shimmer.reader.data.entities.BaseSource
import com.shimmer.reader.data.entities.Book
import com.shimmer.reader.data.entities.BookCharacter
import com.shimmer.reader.data.entities.BookCharacterRelation
import com.shimmer.reader.data.entities.BookGroup
import com.shimmer.reader.data.entities.BookSource
import com.shimmer.reader.data.entities.Bookmark
import com.shimmer.reader.data.entities.DictRule
import com.shimmer.reader.data.entities.HttpTTS
import com.shimmer.reader.data.entities.KeyboardAssist
import com.shimmer.reader.data.entities.ReadAloudSpeakerGroup
import com.shimmer.reader.data.entities.ReadAloudSpeakerGroupItem
import com.shimmer.reader.data.entities.ReadMenuCustomButton
import com.shimmer.reader.data.entities.ReadRecentBook
import com.shimmer.reader.data.entities.ReadRecord
import com.shimmer.reader.data.entities.ReadRecordDaily
import com.shimmer.reader.data.entities.ReplaceRule
import com.shimmer.reader.data.entities.RssSource
import com.shimmer.reader.data.entities.RssStar
import com.shimmer.reader.data.entities.RuleSub
import com.shimmer.reader.data.entities.SearchKeyword
import com.shimmer.reader.data.entities.Server
import com.shimmer.reader.data.entities.TxtTocRule
import com.shimmer.reader.help.AppCloudStorage
import com.shimmer.reader.help.DirectLinkUpload
import com.shimmer.reader.help.book.BookRemarkEntry
import com.shimmer.reader.help.book.BookRemarkStore
import com.shimmer.reader.lib.cloud.S3ContainerManager
import com.shimmer.reader.help.LauncherIconHelp
import com.shimmer.reader.help.book.isLocal
import com.shimmer.reader.help.book.upType
import com.shimmer.reader.help.config.AppConfig
import com.shimmer.reader.help.config.AdvancedTitleDirectoryRestorer
import com.shimmer.reader.help.config.AdvancedTitleDirectoryTree
import com.shimmer.reader.help.config.BubbleDirectoryTransaction
import com.shimmer.reader.help.config.AdvancedTitlePackageManager
import com.shimmer.reader.help.config.BubblePackageManager
import com.shimmer.reader.help.config.LocalConfig
import com.shimmer.reader.help.config.CoverCollectionManager
import com.shimmer.reader.help.config.NavigationBarIconConfig
import com.shimmer.reader.help.config.ReadBookConfig
import com.shimmer.reader.help.config.ThemeConfig
import com.shimmer.reader.help.config.ThemePackageManager
import com.shimmer.reader.help.config.TopBarConfig
import com.shimmer.reader.help.readaloud.speech.SpeechVoiceGroupRepository
import com.shimmer.reader.model.VideoPlay.VIDEO_PREF_NAME
import com.shimmer.reader.model.BookCover
import com.shimmer.reader.model.AutoTask
import com.shimmer.reader.model.AutoTaskImport
import com.shimmer.reader.model.localBook.LocalBook
import com.shimmer.reader.model.localBook.epubcore.template.EpubReaderTemplateStore
import com.shimmer.reader.receiver.ReadGoalWidgetProvider
import com.shimmer.reader.receiver.ReadRankWidgetProvider
import com.shimmer.reader.utils.FileUtils
import com.shimmer.reader.utils.GSON
import com.shimmer.reader.utils.LogUtils
import com.shimmer.reader.utils.defaultSharedPreferences
import com.shimmer.reader.utils.fromJsonArray
import com.shimmer.reader.utils.fromJsonObject
import com.shimmer.reader.utils.externalFiles
import com.shimmer.reader.utils.getFile
import com.shimmer.reader.utils.getPrefBoolean
import com.shimmer.reader.utils.getPrefInt
import com.shimmer.reader.utils.getPrefString
import com.shimmer.reader.utils.getSharedPreferences
import com.shimmer.reader.utils.isContentScheme
import com.shimmer.reader.utils.isJsonArray
import com.shimmer.reader.utils.openInputStream
import com.shimmer.reader.utils.postEvent
import com.shimmer.reader.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

/**
 * 恢复
 */
object Restore {

    private val mutex = Mutex()

    private const val TAG = "Restore"
    private const val RESTORE_INSERT_BATCH_SIZE = 500

    internal val backgroundAssetDirNames = arrayOf(
        PreferKey.bgImage,
        PreferKey.bgImageN,
        PreferKey.bookInfoBgImage,
        PreferKey.bookInfoBgImageN,
        PreferKey.panelBgImage,
        PreferKey.panelBgImageN
    )

    suspend fun restore(context: Context, uri: Uri) {
        LogUtils.d(TAG, "开始恢复备份 uri:$uri")
        kotlin.runCatching {
            if (uri.isContentScheme()) {
                val tempArchive = File(context.cacheDir, "restore_${UUID.randomUUID()}.zip")
                try {
                    DocumentFile.fromSingleUri(context, uri)!!.openInputStream()!!.use { input ->
                        BackupArchiveExtractor.copyToTemporaryFile(input, tempArchive)
                    }
                    BackupArchiveExtractor.extract(tempArchive, File(Backup.backupPath))
                } finally {
                    tempArchive.delete()
                }
            } else {
                BackupArchiveExtractor.extract(File(uri.path!!), File(Backup.backupPath))
            }
        }.onFailure {
            AppLog.put("复制解压文件出错\n${it.localizedMessage}", it)
            return
        }
        kotlin.runCatching {
            restoreLocked(Backup.backupPath)
            LocalConfig.lastBackup = System.currentTimeMillis()
        }.onFailure {
            appCtx.toastOnUi(appCtx.getString(R.string.toast_restore_backup_failed, it.localizedMessage))
            AppLog.put("恢复备份出错\n${it.localizedMessage}", it)
        }
    }

    suspend fun restoreLocked(path: String) {
        mutex.withLock {
            val journalGeneration = RestoreJournal.begin(RestoreJournal.buildSnapshotTargets(path))
            try {
                restore(path)
                RestoreJournal.markPendingValidation(journalGeneration)
            } catch (e: Throwable) {
                RestoreJournal.rollbackNow(
                    "恢复过程异常: ${e.localizedMessage}",
                    journalGeneration
                )
                throw e
            }
        }
    }

    private suspend fun restore(path: String) {
        val aes = BackupAES()
        restoreBooks(path)
        fileToListT<Bookmark>(path, "bookmark.json")?.let {
            insertRestored(it) { items -> appDb.bookmarkDao.insert(*items) }
        }
        fileToListT<BookGroup>(path, "bookGroup.json")?.let {
            insertRestored(it) { items -> appDb.bookGroupDao.insert(*items) }
        }
        fileToListT<BookSource>(path, "bookSource.json")?.let {
            insertRestored(it) { items -> appDb.bookSourceDao.insert(*items) }
        } ?: run {
            val bookSourceFile = File(path, "bookSource.json")
            if (bookSourceFile.exists()) {
                val json = bookSourceFile.readText()
                ImportOldData.importOldSource(json)
            }
        }
        fileToListT<RssSource>(path, "rssSources.json")?.let {
            insertRestored(it) { items -> appDb.rssSourceDao.insert(*items) }
        }
        fileToListT<RssStar>(path, "rssStar.json")?.let {
            insertRestored(it) { items -> appDb.rssStarDao.insert(*items) }
        }
        fileToListT<ReplaceRule>(path, "replaceRule.json")?.let {
            insertRestored(it) { items -> appDb.replaceRuleDao.insert(*items) }
        }
        fileToListT<SearchKeyword>(path, "searchHistory.json")?.let {
            insertRestored(it) { items -> appDb.searchKeywordDao.insert(*items) }
        }
        fileToListT<RuleSub>(path, "sourceSub.json")?.let {
            insertRestored(it) { items -> appDb.ruleSubDao.insert(*items) }
        }
        fileToListT<TxtTocRule>(path, "txtTocRule.json")?.let {
            insertRestored(it) { items -> appDb.txtTocRuleDao.insert(*items) }
        }
        fileToListT<HttpTTS>(path, "httpTTS.json")?.let {
            insertRestored(it) { items -> appDb.httpTTSDao.insert(*items) }
        }
        // 音色组里的成员引用 httpTTS，必须等 httpTTS 落库之后再恢复
        restoreSpeakerGroups(path)
        fileToListT<DictRule>(path, "dictRule.json")?.let {
            insertRestored(it) { items -> appDb.dictRuleDao.insert(*items) }
        }
        fileToListT<KeyboardAssist>(path, "keyboardAssists.json")?.let {
            appDb.keyboardAssistsDao.deleteAll() //先删除所有,保证和备份数据一样
            insertRestored(it) { items -> appDb.keyboardAssistsDao.insert(*items) }
        }
        restoreAutoTasks(path)
        fileToListT<ReadRecord>(path, "readRecord.json")?.let {
            it.forEach { readRecord ->
                //判断是不是本机记录
                if (readRecord.deviceId != androidId) {
                    appDb.readRecordDao.insert(readRecord)
                } else {
                    val time = appDb.readRecordDao
                        .getReadTime(readRecord.deviceId, readRecord.bookName)
                    if (time == null || time < readRecord.readTime) {
                        appDb.readRecordDao.insert(readRecord)
                    }
                }
            }
        }
        restoreBookCharacters(path)
        restoreReadRecordDaily(path)
        restoreRecentBooks(path)
        restoreReadMenuCustomButtons(path)
        restoreBookRemarks(path)
        File(path, "servers.json").takeIf {
            it.exists()
        }?.runCatching {
            var json = readText()
            if (!json.isJsonArray()) {
                json = aes.decryptStr(json)
            }
            GSON.fromJsonArray<Server>(json).getOrNull()?.let {
                insertRestored(it) { items -> appDb.serverDao.insert(*items) }
            }
        }?.onFailure {
            AppLog.put("恢复服务器配置出错\n${it.localizedMessage}", it)
        }
        File(path, DirectLinkUpload.ruleFileName).takeIf {
            it.isFile
        }?.let { ruleFile ->
            runCatching {
                require(ruleFile.length() <= DirectLinkUpload.MAX_RULE_JSON_BYTES.toLong()) {
                    "备份中的直链上传规则超过大小限制"
                }
                ruleFile.readText(Charsets.UTF_8)
            }
                .mapCatching { json -> DirectLinkUpload.importRule(json).getOrThrow() }
                .onFailure { error ->
                    AppLog.put(
                        "备份中的直链上传规则无效，已保留当前配置\n" +
                            (error.localizedMessage ?: appCtx.getString(R.string.unknown_error)),
                        error
                    )
                    appCtx.toastOnUi(R.string.toast_direct_link_rule_invalid)
                }
        }
        //恢复主题配置
        restoreFile(File(path, ThemeConfig.configFileName), File(ThemeConfig.configFilePath)) {
            ThemeConfig.upConfig()
        }
        File(path, BookCover.configFileName).takeIf {
            it.exists()
        }?.runCatching {
            val json = readText()
            BookCover.saveCoverRule(json)
        }?.onFailure {
            AppLog.put("恢复封面规则出错\n${it.localizedMessage}", it)
        }
        if (!BackupConfig.ignoreReadConfig) {
            //恢复阅读界面配置
            File(path, EpubReaderTemplateStore.fileName).takeIf { it.isFile }?.let {
                EpubReaderTemplateStore.restoreJson(it.readText(Charsets.UTF_8))
            }
            restoreFile(File(path, ReadBookConfig.configFileName), File(ReadBookConfig.configFilePath)) {
                ReadBookConfig.initConfigs()
            }
            restoreFile(File(path, ReadBookConfig.shareConfigFileName), File(ReadBookConfig.shareConfigFilePath)) {
                ReadBookConfig.initShareConfig()
            }
        }
        if (!BackupConfig.ignoreReadConfig) {
            listOf(ReadBookConfig.epubConfigFileName, ReadBookConfig.epubShareConfigFileName).forEach { name ->
                restoreFile(File(path, name), File(appCtx.filesDir, name))
            }
            ReadBookConfig.initConfigs()
            ReadBookConfig.initShareConfig()
        }
        restoreBackgroundAssets(path)
        restoreThemePackages(path)
        restoreNavigationIcons(path)
        restoreTopBarPackages(path)
        restoreCoverCollections(path)
        restoreVisualResourcePackages(path)
        restoreSourceRuntime(path)
        appCtx.getSharedPreferences(path, "config")?.all?.let { map ->
            val edit = appCtx.defaultSharedPreferences.edit()

            map.forEach { (key, value) ->
                if (BackupConfig.keyIsNotIgnore(key) &&
                    key != PreferKey.advancedTitleLottieJson &&
                    key != PreferKey.advancedTitleLottiePath
                ) {
                    when (key) {
                        PreferKey.webDavPassword, PreferKey.s3SecretKey, PreferKey.s3SessionToken -> {
                            kotlin.runCatching {
                                aes.decryptStr(value.toString())
                            }.getOrNull()?.let {
                                edit.putString(key, it)
                            } ?: let {
                                if (appCtx.getPrefString(key).isNullOrBlank()) {
                                    edit.putString(key, value.toString())
                                }
                            }
                        }

                        PreferKey.s3Containers -> {
                            edit.putString(key, S3ContainerManager.restoreEncryptedBackupJson(value.toString(), aes))
                        }

                        else -> when (value) {
                            is Int -> edit.putInt(key, value)
                            is Boolean -> edit.putBoolean(key, value)
                            is Long -> edit.putLong(key, value)
                            is Float -> edit.putFloat(key, value)
                            is String -> edit.putString(key, value)
                        }
                    }
                }
            }
            edit.commit()
        }
        normalizeBackgroundPrefs()
        // 恢复进来的密钥还在默认 prefs 里，搬到独立文件，避免下次云备份带出去
        AppConfig.migrateSecretsToPrivatePrefs()
        // The restored preferences can point at a different font folder, and any cached
        // lookup from before the restore would now be answering for the wrong one.
        com.shimmer.reader.help.AppFont.invalidateFontList()
        ReaderDataRepair.repairAfterRestore()
        refreshWebDavAfterRestore()
        restoreReadConfigBackgrounds()
        ReaderDataRepair.repairAfterRestore()
        restoreAppliedUiPackages()
        appCtx.getSharedPreferences(path, "videoConfig")?.all?.let { map ->
            appCtx.getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE).edit().apply {
                map.forEach { (key, value) ->
                    when (value) {
                        is Int -> putInt(key, value)
                        is Boolean -> putBoolean(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                        is String -> putString(key, value)
                    }
                }
                apply()
            }
        }
        AutoTask.refreshSchedule()
        appCtx.toastOnUi(R.string.restore_success)
        withContext(Main) {
            delay(100)
            if (!BuildConfig.DEBUG) {
                LauncherIconHelp.changeIcon(appCtx.getPrefString(PreferKey.launcherIcon))
            }
            ThemeConfig.applyDayNight(appCtx)
        }
    }

    private fun restoreReadRecordDaily(path: String) {
        fileToListT<ReadRecordDaily>(path, "readRecordDaily.json")?.let { items ->
            items.forEach { incoming ->
                val local = appDb.readRecordDailyDao.get(incoming.date)
                if (RestoreMergePolicy.dailyReadTimeShouldReplace(local, incoming)) {
                    appDb.readRecordDailyDao.insert(incoming)
                }
            }
            // 桌面上的阅读目标、排行小组件读的是同一张表，恢复后要主动刷一次
            ReadGoalWidgetProvider.updateAll(appCtx, force = true)
            ReadRankWidgetProvider.updateAll(appCtx, force = true)
        }
    }

    private fun restoreRecentBooks(path: String) {
        fileToListT<ReadRecentBook>(path, "readRecentBooks.json")?.let { items ->
            items.forEach { incoming ->
                val local = appDb.readRecentBookDao.get(incoming.bookUrl)
                if (RestoreMergePolicy.recentBookShouldReplace(local, incoming)) {
                    appDb.readRecentBookDao.insert(incoming)
                }
            }
        }
    }

    /**
     * 自定义阅读菜单按钮的图标存在 externalFiles/readMenuIcons 下，备份包里是同名目录。
     * 恢复时先落图标文件，再把 JSON 里的绝对路径改成新机器上的路径。
     */
    private fun restoreReadMenuIcons(path: String): Map<String, String> {
        val sourceDir = File(path, Backup.readMenuIconsDirName)
        if (!sourceDir.isDirectory) return emptyMap()
        val targetDir = appCtx.externalFiles.getFile(Backup.readMenuIconsDirName).apply { mkdirs() }
        val restored = hashMapOf<String, String>()
        sourceDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            runCatching {
                val target = File(targetDir, file.name)
                file.copyTo(target, overwrite = true)
                restored[file.name] = target.absolutePath
            }.onFailure {
                AppLog.put("恢复阅读菜单按钮图标出错 ${file.name}\n${it.localizedMessage}", it)
            }
        }
        return restored
    }

    private fun restoreReadMenuCustomButtons(path: String) {
        val items = fileToListT<ReadMenuCustomButton>(path, "readMenuCustomButtons.json") ?: return
        val icons = restoreReadMenuIcons(path)
        val existingNames = appDb.readMenuCustomButtonDao.all()
            .map { it.name.trim() }
            .filter { it.isNotEmpty() }
            .toMutableSet()
        var order = appDb.readMenuCustomButtonDao.maxOrder() ?: 0
        items.forEach { incoming ->
            val name = incoming.name.trim()
            // 同名按钮视为已经存在，跳过，避免覆盖本机改过的脚本
            if (name.isNotEmpty() && !existingNames.add(name)) return@forEach
            order += 1
            val iconName = incoming.iconPath
                .takeIf { it.isNotBlank() }
                ?.let { File(it).name }
            val iconPath = iconName?.let { icons[it] } ?: incoming.iconPath
            appDb.readMenuCustomButtonDao.insert(
                incoming.copy(id = 0L, order = order, iconPath = iconPath)
            )
        }
    }

    /**
     * 恢复朗读音色组：先按名字把「备份里的组」对到「本机的组」，再按旧 id → 新 id 写成员。
     * 组名相同就并入本机组（成员去重后追加），否则新建一组挂在末尾。
     */
    /**
     * 书籍备注：按 bookUrl 合并，备份里的非空备注覆盖本机同名条目。
     */
    private fun restoreBookRemarks(path: String) {
        val entries = fileToListT<BookRemarkEntry>(path, Backup.bookRemarksFileName) ?: return
        if (entries.isEmpty()) return
        BookRemarkStore.restoreFromBackup(entries)
    }

    private fun restoreSpeakerGroups(path: String) {
        val groups = fileToListT<ReadAloudSpeakerGroup>(path, Backup.speakerGroupsFileName) ?: return
        if (groups.isEmpty()) return
        val items = fileToListT<ReadAloudSpeakerGroupItem>(path, Backup.speakerGroupItemsFileName)
            .orEmpty()
        val plan = SpeakerGroupRestorePlanner.plan(
            localGroups = appDb.readAloudSpeakerGroupDao.groups(),
            localItems = appDb.readAloudSpeakerGroupDao.items(),
            incomingGroups = groups,
            incomingItems = items,
            isInvalidGroupName = SpeechVoiceGroupRepository::isInvalidGroupName
        )
        // 占位 id 换成真正入库后的自增 id，成员才能挂对组
        val realGroupIds = hashMapOf<Long, Long>()
        plan.groups.forEach { group ->
            realGroupIds[group.id] = appDb.readAloudSpeakerGroupDao.insertGroup(group.copy(id = 0L))
        }
        val restoredItems = plan.items.mapNotNull { item ->
            val groupId = realGroupIds[item.groupId] ?: item.groupId.takeIf { it > 0L }
                ?: return@mapNotNull null
            item.copy(groupId = groupId)
        }
        restoredItems.chunked(RESTORE_INSERT_BATCH_SIZE).forEach { chunk ->
            appDb.readAloudSpeakerGroupDao.insertItems(chunk)
        }
    }

    private fun restoreBookCharacters(path: String) {
        val characters = fileToListT<BookCharacter>(path, Backup.bookCharactersFileName) ?: return
        kotlin.runCatching {
            restoreBookCharacterAvatars(path)
            val idMap = hashMapOf<Long, Long>()
            characters.forEach { character ->
                val oldId = character.id
                val normalized = character.copy(
                    avatar = restoreBookCharacterAvatarPath(character.avatar),
                    updatedAt = character.updatedAt.takeIf { it > 0 } ?: System.currentTimeMillis()
                )
                val exists = appDb.bookCharacterDao.getCharacter(normalized.bookUrl, normalized.name)
                val newId = if (exists != null) {
                    appDb.bookCharacterDao.updateCharacter(normalized.copy(id = exists.id))
                    exists.id
                } else {
                    appDb.bookCharacterDao.insertCharacter(normalized.copy(id = 0L))
                }
                if (oldId > 0L) {
                    idMap[oldId] = newId
                }
            }
            fileToListT<BookCharacterRelation>(path, Backup.bookCharacterRelationsFileName)
                ?.forEach { relation ->
                    val fromId = idMap[relation.fromCharacterId] ?: return@forEach
                    val toId = idMap[relation.toCharacterId] ?: return@forEach
                    val saving = relation.copy(
                        id = 0L,
                        fromCharacterId = fromId,
                        toCharacterId = toId,
                        relationName = relation.relationName.ifBlank { "关系" },
                        updatedAt = relation.updatedAt.takeIf { it > 0 } ?: System.currentTimeMillis()
                    )
                    val exists = appDb.bookCharacterDao.getRelation(
                        saving.bookUrl,
                        saving.fromCharacterId,
                        saving.toCharacterId,
                        saving.relationName
                    )
                    if (exists != null) {
                        appDb.bookCharacterDao.updateRelation(saving.copy(id = exists.id))
                    } else {
                        appDb.bookCharacterDao.insertRelation(saving)
                    }
                }
        }.onFailure {
            AppLog.put("恢复角色资料出错\n${it.localizedMessage}", it)
        }
    }

    private fun restoreAutoTasks(path: String) {
        val file = File(path, "autoTask.json")
        if (!file.isFile) return
        runCatching {
            val rules = AutoTaskImport.parse(file.readText(Charsets.UTF_8)).getOrThrow()
            if (rules.isNotEmpty()) {
                AutoTask.upsert(rules)
            }
        }.onFailure {
            AppLog.put("恢复定时任务出错\n${it.localizedMessage}", it)
            appCtx.toastOnUi(R.string.toast_schedule_restore_failed)
        }
    }

    private fun restoreBookCharacterAvatars(path: String) {
        val sourceDir = File(path, Backup.bookCharacterAvatarsDirName)
        if (!sourceDir.exists() || !sourceDir.isDirectory) return
        val targetDir = appCtx.externalFiles.getFile("bookCharacters", "avatars")
        copyDir(sourceDir, targetDir)
    }

    private fun restoreBookCharacterAvatarPath(avatar: String): String {
        if (avatar.isBlank() || avatar.startsWith("http", ignoreCase = true)) {
            return avatar
        }
        val fileName = File(avatar).name.takeIf { it.isNotBlank() } ?: return avatar
        val restoredFile = appCtx.externalFiles.getFile("bookCharacters", "avatars", fileName)
        return restoredFile.takeIf { it.exists() }?.absolutePath ?: avatar
    }

    private fun restoreSourceRuntime(path: String) {
        if (BackupConfig.ignoreSourceRuntime) return
        File(path, "sourceRuntime.json").takeIf { it.exists() }?.runCatching {
            val backup = GSON.fromJsonObject<SourceRuntimeBackup>(readText()).getOrNull()
                ?: return@runCatching
            backup.items.forEach { item ->
                val source = when (item.sourceType) {
                    "bookSource" -> appDb.bookSourceDao.getBookSource(item.sourceKey)
                    "rssSource" -> appDb.rssSourceDao.getByKey(item.sourceKey)
                    "httpTts" -> item.sourceKey.substringAfter("httpTts:").toLongOrNull()
                        ?.let { appDb.httpTTSDao.get(it) }
                    else -> null
                } ?: return@forEach
                restoreSourceRuntimeItem(source, item)
            }
        }?.onFailure {
            AppLog.put("恢复源运行期数据出错\n${it.localizedMessage}", it)
        }
    }

    private fun restoreSourceRuntimeItem(source: BaseSource, item: SourceRuntimeBackupItem) {
        item.loginInfo?.takeIf { it.isNotEmpty() }?.let {
            source.putLoginInfo(GSON.toJson(it))
        }
        source.putVariable(item.sourceVariable?.takeIf { it.isNotBlank() })
        item.sourceValues.forEach { (key, value) ->
            source.put(key, value)
        }
    }

    private inline fun <reified T> insertRestored(
        items: List<T>,
        insert: (Array<T>) -> Unit
    ) {
        items.chunked(RESTORE_INSERT_BATCH_SIZE).forEach { chunk ->
            insert(chunk.toTypedArray())
        }
    }

    private inline fun <reified T> fileToListT(path: String, fileName: String): List<T>? {
        try {
            val file = File(path, fileName)
            if (file.exists()) {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件大小 ${file.length()}")
                FileInputStream(file).use {
                    return GSON.fromJsonArray<T>(it).getOrThrow().also { list ->
                        LogUtils.d(TAG, "阅读恢复备份 $fileName 列表大小 ${list.size}")
                    }
                }
            } else {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件不存在")
            }
        } catch (e: Exception) {
            AppLog.put("$fileName\n读取解析出错\n${e.localizedMessage}", e)
            appCtx.toastOnUi(appCtx.getString(R.string.toast_read_file_failed, fileName, e.localizedMessage))
        }
        return null
    }

    private fun restoreBooks(path: String) {
        val fileName = "bookshelf.json"
        try {
            val file = File(path, fileName)
            if (file.exists()) {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件大小 ${file.length()}")
                val pendingNewBooks = ArrayList<Book>(RESTORE_INSERT_BATCH_SIZE)
                val ignoreLocalBook = BackupConfig.ignoreLocalBook
                var restoredCount = 0
                fun flushNewBooks() {
                    if (pendingNewBooks.isEmpty()) return
                    appDb.bookDao.insert(*pendingNewBooks.toTypedArray())
                    pendingNewBooks.clear()
                }
                forEachBookBackup(file) { index, book ->
                    book.upType()
                    if (book.isLocal) {
                        book.coverUrl = LocalBook.getCoverPath(book)
                        if (ignoreLocalBook) return@forEachBookBackup
                    }
                    if (appDb.bookDao.has(book.bookUrl)) {
                        try {
                            appDb.bookDao.update(book)
                        } catch (_: SQLiteConstraintException) {
                            appDb.bookDao.insert(book)
                        }
                    } else {
                        pendingNewBooks.add(book)
                        if (pendingNewBooks.size >= RESTORE_INSERT_BATCH_SIZE) {
                            flushNewBooks()
                        }
                    }
                    restoredCount++
                }
                flushNewBooks()
                LogUtils.d(TAG, "阅读恢复备份 $fileName 列表大小 $restoredCount")
            } else {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件不存在")
            }
        } catch (e: Exception) {
            AppLog.put("$fileName\n读取解析出错\n${e.localizedMessage}", e)
            appCtx.toastOnUi(appCtx.getString(R.string.toast_read_file_failed, fileName, e.localizedMessage))
        }
    }

    internal fun forEachBookBackup(
        file: File,
        onError: (Int, Throwable) -> Unit = { index, error ->
            AppLog.put(
                "bookshelf.json 第${index + 1}项读取失败\n${error.localizedMessage}",
                error
            )
        },
        onBook: (Int, Book) -> Unit
    ) {
        file.reader(Charsets.UTF_8).buffered().use { input ->
            JsonReader(input).use { reader ->
                reader.beginArray()
                var index = 0
                while (reader.hasNext()) {
                    val currentIndex = index++
                    val element = JsonParser.parseReader(reader)
                    val bookJson = element.deepCopy()
                    sanitizeBookJson(bookJson)
                    runCatching {
                        GSON.fromJson(bookJson, Book::class.java)
                    }.onSuccess { book ->
                        if (book != null) onBook(currentIndex, book)
                    }.onFailure { error ->
                        onError(currentIndex, error)
                    }
                }
                reader.endArray()
            }
        }
    }

    private fun sanitizeBookJson(element: JsonElement) {
        if (!element.isJsonObject) {
            return
        }
        val bookJson = element.asJsonObject
        val readConfig = bookJson.get("readConfig") ?: return
        if (!readConfig.isJsonObject) {
            bookJson.remove("readConfig")
            return
        }
        sanitizeReadConfigJson(readConfig.asJsonObject)
    }

    private fun sanitizeReadConfigJson(readConfig: JsonObject) {
        val startDate = readConfig.get("startDate") ?: return
        if (startDate.isJsonPrimitive && startDate.asJsonPrimitive.isString) {
            val legacyStartDate = runCatching {
                JsonParser.parseString(startDate.asString)
            }.getOrNull()
            if (legacyStartDate?.isJsonObject == true && legacyStartDate.asJsonObject.isValidLocalDateJson()) {
                readConfig.add("startDate", legacyStartDate)
            } else {
                readConfig.remove("startDate")
            }
        } else if (startDate.isJsonObject && !startDate.asJsonObject.isValidLocalDateJson()) {
            readConfig.remove("startDate")
        }
    }

    private fun JsonObject.isValidLocalDateJson(): Boolean {
        val year = getIntOrNull("year") ?: return true
        val month = getIntOrNull("month") ?: return true
        val day = getIntOrNull("day") ?: return true
        return year > 0 && month in 1..12 && day in 1..31
    }

    private fun JsonObject.getIntOrNull(name: String): Int? {
        val value = get(name)?.takeIf { it.isJsonPrimitive } ?: return null
        return runCatching { value.asInt }.getOrNull()
    }

    private fun restoreBackgroundAssets(path: String) {
        backgroundAssetDirNames.forEach { dirName ->
            restorePackageDirectory(File(path, dirName), appCtx.externalFiles.getFile(dirName))
        }
    }

    private suspend fun restoreReadConfigBackgrounds() {
        val names = linkedSetOf<String>()
        fun collect(config: ReadBookConfig.Config) {
            readConfigBgFileName(config.bgType, config.bgStr)?.let(names::add)
            readConfigBgFileName(config.bgTypeNight, config.bgStrNight)?.let(names::add)
            readConfigBgFileName(config.bgTypeEInk, config.bgStrEInk)?.let(names::add)
        }
        ReadBookConfig.allLayoutConfigs().forEach(::collect)
        if (names.isEmpty()) return
        val restored = AppCloudStorage.downBgs(names)
        if (restored.isEmpty()) return
        var changed = false
        fun normalize(config: ReadBookConfig.Config) {
            if (normalizeReadConfigBg(config, restored)) {
                changed = true
            }
        }
        ReadBookConfig.allLayoutConfigs().forEach(::normalize)
        if (!changed) return
        runCatching {
            ReadBookConfig.saveLayoutFiles()
        }.onFailure {
            AppLog.put("恢复正文背景图片配置出错\n${it.localizedMessage}", it)
        }
    }

    private fun normalizeReadConfigBg(
        config: ReadBookConfig.Config,
        restored: Map<String, File>
    ): Boolean {
        var changed = false
        fun restorePath(bgType: Int, bgStr: String): String? {
            val fileName = readConfigBgFileName(bgType, bgStr) ?: return null
            return restored[fileName]?.absolutePath
        }
        restorePath(config.bgType, config.bgStr)?.let {
            if (config.bgStr != it) {
                config.bgStr = it
                changed = true
            }
        }
        restorePath(config.bgTypeNight, config.bgStrNight)?.let {
            if (config.bgStrNight != it) {
                config.bgStrNight = it
                changed = true
            }
        }
        restorePath(config.bgTypeEInk, config.bgStrEInk)?.let {
            if (config.bgStrEInk != it) {
                config.bgStrEInk = it
                changed = true
            }
        }
        return changed
    }

    private fun readConfigBgFileName(bgType: Int, bgStr: String?): String? {
        if (bgType != 2) return null
        val value = bgStr?.trim().orEmpty()
        if (value.isBlank() || value.startsWith("http", ignoreCase = true)) return null
        return File(value).name.takeIf { it.isNotBlank() }
    }

    private fun restoreThemePackages(path: String) {
        restorePackageDirectory(File(path, "themePackages"), ThemePackageManager.rootDir)
    }

    private fun restoreNavigationIcons(path: String) {
        restorePackageDirectory(File(path, "navigationBarPackages"), NavigationBarIconConfig.rootDir)
    }

    private fun restoreTopBarPackages(path: String) {
        restorePackageDirectory(File(path, "topBarPackages"), TopBarConfig.rootDir)
    }

    private fun restoreVisualResourcePackages(path: String) {
        com.shimmer.reader.help.reader.ReaderAssets.store.restoreFrom(
            File(path, com.shimmer.reader.help.reader.ReaderAssets.BACKUP_DIR)
        )
        com.shimmer.reader.help.book.highlight.HighlightRules.store.restoreFrom(
            File(path, com.shimmer.reader.help.book.highlight.HighlightRules.BACKUP_DIR)
        )
        File(path, Backup.advancedTitlePackagesDirName)
            .takeIf { it.isDirectory }
            ?.let { sourceDir ->
                AdvancedTitlePackageManager.restorePackagesFrom(sourceDir)
            }
        restorePackageDirectory(
            sourceDir = File(path, Backup.bubblePackagesDirName),
            targetDir = BubblePackageManager.rootDir
        ) {
            BubblePackageManager.invalidateCurrentEntry()
        }
    }

    internal fun restorePackageDirectory(
        sourceDir: File,
        targetDir: File,
        afterRestore: () -> Unit = {}
    ) {
        if (!sourceDir.exists()) return
        // Complete and verify the copy before touching the live directory. Propagate any
        // install failure so restoreLocked can roll back the other journaled resources too.
        AdvancedTitleDirectoryRestorer(
            mutationLock = this,
            expectedTargetParent = requireNotNull(targetDir.parentFile),
            verifyInstalledRoot = { AdvancedTitleDirectoryTree.verifyEquivalent(sourceDir, it) },
            invalidateCache = afterRestore
        ).restore(sourceDir, targetDir)
    }

    /** The same non-destructive replacement is used when restoring journal snapshots. */
    internal fun restoreFile(source: File, requestedTarget: File, afterRestore: () -> Unit = {}) {
        if (!source.exists()) return
        require(source.isFile) { "备份配置文件无效：${source.name}" }
        val parent = requireNotNull(requestedTarget.parentFile).canonicalFile
        check(parent.isDirectory || parent.mkdirs()) { "无法创建恢复目录" }
        val target = AdvancedTitleDirectoryTree.resolveDirectChild(requestedTarget, parent)
        require(!target.exists() || target.isFile) { "恢复目标不是文件：${target.name}" }
        AdvancedTitleDirectoryTree.requireDisjoint(source, target)
        val staging = File(parent, ".${target.name}.staging-${UUID.randomUUID()}")
        val backup = File(parent, ".${target.name}.backup-${UUID.randomUUID()}")
        check(staging.createNewFile()) { "无法创建恢复临时文件" }
        try {
            val copied = FileOutputStream(staging).use { output ->
                val count = source.inputStream().use { it.copyTo(output) }
                output.fd.sync()
                count
            }
            check(copied == source.length() && staging.length() == copied) { "备份配置文件复制不完整" }
            BubbleDirectoryTransaction().install(target, staging, backup) { afterRestore() }
            if (!AdvancedTitleDirectoryRestorer.cleanupRestoreArtifacts(target)) {
                runCatching { AppLog.put("无法清理已恢复配置的临时文件：${target.name}") }
            }
        } finally {
            staging.delete()
        }
    }

    private suspend fun refreshWebDavAfterRestore() {
        kotlin.runCatching {
            AppCloudStorage.upConfig()
        }.onFailure {
            AppLog.put("refresh WebDAV after restore failed\n${it.localizedMessage}", it)
        }
    }

    private suspend fun restoreAppliedUiPackages() {
        kotlin.runCatching {
            ThemePackageManager.restoreAppliedThemes(appCtx)
        }.onFailure {
            AppLog.put("恢复主题包出错\n${it.localizedMessage}", it)
        }
        listOf(false, true).forEach { isNight ->
            kotlin.runCatching { TopBarConfig.restoreApplied(isNight) }.onFailure {
                AppLog.put("恢复顶栏包出错\n${it.localizedMessage}", it)
            }
            kotlin.runCatching { NavigationBarIconConfig.restoreApplied(isNight) }.onFailure {
                AppLog.put("恢复底栏包出错\n${it.localizedMessage}", it)
            }
        }
        postEvent(EventBus.RECREATE, "")
        postEvent(EventBus.TOP_BAR_CHANGED, AppConfig.isNightTheme)
        postEvent(EventBus.NAVIGATION_BAR_CHANGED, AppConfig.isNightTheme)
    }
    private fun restoreCoverCollections(path: String) {
        restorePackageDirectory(File(path, "coverCollections"), CoverCollectionManager.rootDir)
    }

    private fun normalizeBackgroundPrefs() {
        val edit = appCtx.defaultSharedPreferences.edit()
        var changed = false
        backgroundAssetDirNames.forEach { key ->
            val current = appCtx.getPrefString(key) ?: return@forEach
            if (current.isBlank() || current.startsWith("http")) return@forEach
            if (File(current).exists()) return@forEach
            val fileName = File(current).name.takeIf { it.isNotBlank() } ?: return@forEach
            val restoredFile = appCtx.externalFiles.getFile(key, fileName)
            if (restoredFile.exists()) {
                edit.putString(key, restoredFile.absolutePath)
                changed = true
            }
        }
        if (changed) {
            edit.commit()
        }
    }

    private fun normalizeStringPrefs() {
        val stringKeys = setOf(
            PreferKey.language,
            PreferKey.themeMode,
            PreferKey.userAgent,
            PreferKey.customHosts,
            PreferKey.bookGroupStyle,
            PreferKey.bookshelfHiddenTags,
            PreferKey.bookshelfGroupTags,
            PreferKey.ttsEngine,
            PreferKey.prevKeys,
            PreferKey.nextKeys,
            PreferKey.mergedDiscoveryRssTarget,
            PreferKey.modernDiscoverySourceUrl,
            PreferKey.modernRssSourceUrl,
            PreferKey.aiProviderList,
            PreferKey.aiCurrentProviderId,
            PreferKey.aiModelConfigList,
            PreferKey.aiCurrentModelId,
            PreferKey.aiMcpServerList,
            PreferKey.aiChatSessionList,
            PreferKey.aiReadHistoryList,
            PreferKey.themePackageSyncTasks,
            PreferKey.aiCurrentChatSessionId,
            PreferKey.aiChatCompanionList,
            PreferKey.aiCurrentChatCompanionId,
            PreferKey.aiChatAutoSpeakEnabled,
            PreferKey.aiSystemPrompt,
            PreferKey.aiSkillPrompt,
            PreferKey.aiSkillList,
            PreferKey.aiWorldBookList,
            PreferKey.aiTavilyApiKey,
            PreferKey.aiTavilyBaseUrl,
            PreferKey.aiTavilySearchDepth,
            PreferKey.aiTavilyTopic,
            PreferKey.aiBaseUrl,
            PreferKey.aiApiKey,
            PreferKey.aiCurrentModel,
            PreferKey.aiModelList,
            PreferKey.bookshelfLayout,
            PreferKey.bookshelfSort,
            PreferKey.bookshelfReturnToTopAfterRead,
            PreferKey.bookExportFileName,
            PreferKey.bookImportFileName,
            PreferKey.episodeExportFileName,
            PreferKey.fontFolder,
            PreferKey.backupPath,
            PreferKey.webDavUrl,
            PreferKey.webDavAccount,
            PreferKey.webDavPassword,
            PreferKey.webDavDir,
            PreferKey.cloudStorageType,
            PreferKey.s3Endpoint,
            PreferKey.s3Region,
            PreferKey.s3Bucket,
            PreferKey.s3Prefix,
            PreferKey.s3AccessKey,
            PreferKey.s3SecretKey,
            PreferKey.s3SessionToken,
            PreferKey.s3Containers,
            PreferKey.s3ContainerSelections,
            PreferKey.exportType,
            PreferKey.chineseConverterType,
            PreferKey.launcherIcon,
            PreferKey.systemTypefaces,
            PreferKey.uiFontPath,
            PreferKey.uiFontPathN,
            PreferKey.titleFontPath,
            PreferKey.titleFontPathN,
            PreferKey.uiFontColor,
            PreferKey.uiFontColorN,
            PreferKey.titleFontColor,
            PreferKey.titleFontColorN,
            PreferKey.bottomBarEffectMode,
            PreferKey.bottomBarLayoutMode,
            PreferKey.bottomBarSidebarGravity,
            PreferKey.uiCornerScale,
            PreferKey.uiCornerScaleN,
            PreferKey.themeCardColor,
            PreferKey.themeCardColorN,
            PreferKey.themeMutedColor,
            PreferKey.themeMutedColorN,
            PreferKey.themeSearchFieldBackgroundColor,
            PreferKey.themeSearchFieldBackgroundColorN,
            PreferKey.themeTabBackgroundColor,
            PreferKey.themeTabBackgroundColorN,
            PreferKey.themeShelfColor,
            PreferKey.themeShelfColorN,
            PreferKey.uiCornerEffectMode,
            PreferKey.bookCoverShadow,
            PreferKey.defaultCover,
            PreferKey.defaultCoverDark,
            PreferKey.screenOrientation,
            PreferKey.exportCharset,
            PreferKey.mangaFooterConfig,
            PreferKey.mangaColorFilter,
            PreferKey.contentSelectMenuConfig,
            PreferKey.contentSelectDefaultOpen,
            PreferKey.contentSelectSearchEngines,
            PreferKey.contentSelectSearchEngineId,
            PreferKey.advancedTitleConfig,
            PreferKey.advancedTitleLottieJson,
            PreferKey.advancedTitleLottiePath,
            PreferKey.advancedTitlePackage,
            PreferKey.advancedTitleHeightFactor,
            PreferKey.doublePageHorizontal,
            PreferKey.defaultBookTreeUri,
            PreferKey.readRecordComponents,
            PreferKey.readRecordRecentSnapshots,
            PreferKey.readRecordGoalConfig,
            PreferKey.localBookImportSort,
            PreferKey.welcomeImage,
            PreferKey.welcomeImageDark,
            PreferKey.welcomeShowText,
            PreferKey.welcomeShowTextDark,
            PreferKey.progressBarBehavior,
            PreferKey.webDavDeviceName,
            PreferKey.defaultHomePage,
            PreferKey.clickImgWay,
            PreferKey.updateToVariant,
            PreferKey.dThemeName,
            PreferKey.dNThemeName,
            PreferKey.bgImage,
            PreferKey.bookInfoBgImage,
            PreferKey.bgImageN,
            PreferKey.bookInfoBgImageN,
            PreferKey.panelBgImage,
            PreferKey.panelBgImageN,
            PreferKey.navigationBarPackageDay,
            PreferKey.navigationBarPackageNight
        )
        val all = appCtx.defaultSharedPreferences.all
        val edit = appCtx.defaultSharedPreferences.edit()
        var changed = false
        stringKeys.forEach { key ->
            val value = all[key] ?: return@forEach
            if (value !is String) {
                edit.putString(key, value.toString())
                changed = true
            }
        }
        if (changed) {
            edit.commit()
        }
    }

    private fun copyDir(source: File, target: File) {
        if (!target.exists()) {
            target.mkdirs()
        }
        source.listFiles()?.forEach { file ->
            val targetFile = File(target, file.name)
            if (file.isDirectory) {
                copyDir(file, targetFile)
            } else {
                targetFile.parentFile?.mkdirs()
                file.copyTo(targetFile, overwrite = true)
            }
        }
    }

}
