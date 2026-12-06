package com.shimmer.reader.utils

import com.shimmer.reader.help.globalExecutor
import java.util.logging.FileHandler
import java.util.logging.LogRecord

/**
 * 日志写入交给全局线程池，避免主线程被磁盘 IO 卡住。
 *
 * 同时用上 [FileHandler] 自带的按大小滚动：单文件 5MB、保留 2 份。之前只按 7 天清理，
 * 长期不重启的设备（或一直挂着前台服务）单个日志文件能涨到几百 MB。
 * 注意滚动要求文件名里带 %g，由调用方拼好。
 */
class AsyncFileHandler(
    pattern: String,
    limit: Int = LOG_LIMIT_BYTES,
    count: Int = LOG_FILE_COUNT,
) : FileHandler(pattern, limit, count, true) {

    override fun publish(record: LogRecord?) {
        if (!isLoggable(record)) {
            return
        }
        globalExecutor.execute {
            super.publish(record)
        }
    }

    companion object {
        private const val LOG_LIMIT_BYTES = 5 * 1024 * 1024
        private const val LOG_FILE_COUNT = 2
    }
}
