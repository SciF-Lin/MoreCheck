package com.morecheck.data.gdut

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 教务课表的本地持久化（拉取的原始 JSON + 元数据）。
 *
 * ## 为什么用文件而不是 DataStore Preferences
 *
 * 整学期课表原始 JSON 有几十 KB，Preferences 是"小键值"存储，放大字符串既不便于
 * 查看也拖慢每次 `data` 读取。这里用 `filesDir` 下一个独立 JSON 文件，结构清晰、
 * 读写一次到位。内置的 `curriculum.ics` 仍在 assets，两者互不干扰。
 *
 * ## 存原始 JSON 而非展开后的 course 列表
 *
 * [GdutTimetableParser] 是纯函数、解析只需毫秒级，因此存"原始 JSON + 开学周一"
 * 而不是展开后的实例：一来体积小得多，二来解析器若改进，下次启动自动用新逻辑重解析，
 * 不必让用户重新登录拉取。
 */
class GdutTimetableStore(private val appContext: Context) {

    private val file: File
        get() = File(appContext.filesDir, FILE_NAME)

    /** 是否存在已导入的教务课表。 */
    fun hasImported(): Boolean = file.exists() && file.length() > 0

    /** 读取缓存；文件损坏/缺失返回 null（调用方回落到内置课表）。 */
    suspend fun load(): Cached? = withContext(Dispatchers.IO) {
        if (!hasImported()) return@withContext null
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            Cached(
                rawJson = json.getString("rawJson"),
                weekOneMonday = json.getString("weekOneMonday"),
                semesterCode = json.getString("semesterCode"),
                semesterName = json.getString("semesterName"),
                fetchedAt = json.getLong("fetchedAt")
            )
        }.getOrNull()
    }

    /** 同步读取（供启动时 TimetableRepository 构造期内联解析，避免额外切线程）。 */
    fun loadBlocking(): Cached? {
        if (!hasImported()) return null
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            Cached(
                rawJson = json.getString("rawJson"),
                weekOneMonday = json.getString("weekOneMonday"),
                semesterCode = json.getString("semesterCode"),
                semesterName = json.getString("semesterName"),
                fetchedAt = json.getLong("fetchedAt")
            )
        }.getOrNull()
    }

    /** 保存一份拉取结果。先写临时文件再原子替换，避免写一半崩溃留下坏文件。 */
    suspend fun save(
        rawJson: String,
        weekOneMonday: String?,
        semesterCode: String,
        semesterName: String
    ) = withContext(Dispatchers.IO) {
        val json = JSONObject().apply {
            put("rawJson", rawJson)
            put("weekOneMonday", weekOneMonday.orEmpty())
            put("semesterCode", semesterCode)
            put("semesterName", semesterName)
            put("fetchedAt", System.currentTimeMillis())
        }
        val tmp = File(appContext.filesDir, "$FILE_NAME.tmp")
        tmp.writeText(json.toString(), Charsets.UTF_8)
        // 先删旧文件再原子重命名；Windows/部分文件系统 renameTo 不覆盖已存在文件。
        if (file.exists()) file.delete()
        tmp.renameTo(file)
    }

    /** 删除缓存，回到内置课表。 */
    suspend fun clear() = withContext(Dispatchers.IO) {
        runCatching { if (file.exists()) file.delete() }
    }

    /** 一份已缓存的教务课表。 */
    data class Cached(
        val rawJson: String,
        val weekOneMonday: String,
        val semesterCode: String,
        val semesterName: String,
        val fetchedAt: Long
    ) {
        /** 开学周一（可能为空串 = 未校准），解析成 LocalDate。 */
        val mondayDate: java.time.LocalDate?
            get() = weekOneMonday.takeIf { it.isNotBlank() }
                ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
    }

    companion object {
        private const val FILE_NAME = "gdut_timetable.json"
    }
}
