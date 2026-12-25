package com.morecheck.data.gdut

import com.morecheck.data.Course
import com.morecheck.data.Timetable
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.text.Normalizer

/**
 * 广工教务课表解析器（纯逻辑，零 Android 依赖）。
 *
 * ## 数据来源与职责
 *
 * 教务 `xsgrkbcx!getKbRq.action` 返回的是「整学期每周每节课」的原始 JSON 记录，
 * 字段是拼音缩写（`kcmc` / `xq` / `jcdm` / `zc` / `jxcdmc` …）。本解析器做两件事：
 *
 * 1. [parse]：宽容地把任意嵌套 JSON 里的上课记录读出来，字段用别名表匹配，
 *    合并成「课程 + 槽位（星期 / 节次 / 周次 / 教室）」结构，附 warnings 供用户核对；
 * 2. [expandToTimetable]：把「周次槽位」按开学第 1 周周一 + 广工 12 节次时刻表
 *    展开成应用既有的 [Course] 实例（每节课一个具体日期时间），从而**完整复用**
 *    课程表现有的「今天 / 本周 / 本月 / 全部课程 / 搜索 / 上课提醒」全部视图。
 *
 * 移植自 gdut-help-rebuild 的 `src/lib/timetable-import.ts`（JSON 分支）。
 * 刻意**不**移植 ICS 分支：内置 ICS 已有 [com.morecheck.data.TimetableParser] 处理，
 * 教务直连返回的是 JSON，两条路互不重叠。
 *
 * ## 为什么是纯逻辑
 *
 * 与项目既有纪律一致（`TimetableParser` / `domain/`）：输入 [String]、输出纯 Kotlin
 * 对象，不引用任何 `android.*`，可在 `src/test` 里直接 JVM 单测。org.json 在
 * Android 运行时自带、JVM 单测由 build.gradle 的 `testImplementation` 提供，两边通用。
 */
object GdutTimetableParser {

    // ── 模型 ─────────────────────────────────────────────────────────────────

    /** 一个上课时间段：星期 [weekday]、第 [periodStart]-[periodEnd] 节、上课 [weeks] 周次。 */
    data class Slot(
        val weekday: Int,
        val periodStart: Int,
        val periodEnd: Int,
        val weeks: List<Int>,
        val location: String?
    )

    /** 一门课（可能由多条记录合并而来）。 */
    data class Course(
        val importKey: String,
        val name: String,
        val teacher: String?,
        val location: String?,
        val slots: List<Slot>
    )

    /** 解析结果。 */
    data class ParseResult(
        val courses: List<Course>,
        val warnings: List<String>,
        val records: Int
    )

    /** 教务可选学期。 */
    data class Semester(val code: String, val name: String)

    // ── 字段别名表（拼音缩写 / 英文 / 中文，忽略大小写）───────────────────────

    private val FIELD_ALIASES: Map<String, List<String>> = mapOf(
        "code" to listOf("kcdm", "courseCode", "course_code", "kch", "课程代码", "课程号"),
        "name" to listOf("kcmc", "kcm", "courseName", "course_name", "name", "课程名称", "课程名", "课程"),
        "teacher" to listOf("teaxms", "jsxm", "xm_js", "teacherName", "teacher", "skjs", "教师", "任课教师", "授课教师", "老师"),
        "location" to listOf("jxcdmc", "jxcd", "cdmc", "jsmc", "classroom", "room", "location", "教学场地", "上课地点", "教室", "地点"),
        "weekday" to listOf("xq", "xqj", "weekday", "week_day", "dayOfWeek", "day", "星期"),
        "periods" to listOf("jcdm", "jcdm2", "jc", "jcs", "jcor", "sections", "periods", "section", "节次"),
        "periodStart" to listOf("ksjc", "qsjc", "startSection", "start_section", "periodStart", "开始节次"),
        "periodEnd" to listOf("jsjc", "jzjc", "endSection", "end_section", "periodEnd", "结束节次"),
        "weeks" to listOf("zcs", "zcd", "zc", "skzc", "weeks", "week", "weekList", "周次", "上课周次")
    )

    // ── 广工节次表（与 gdut-help 的 getPeriods() 一致）────────────────────────

    /** 第 i 节课的起止时刻（下标 0 = 第 1 节）。 */
    private val PERIODS: List<Pair<LocalTime, LocalTime>> = listOf(
        LocalTime.of(8, 30) to LocalTime.of(9, 15),
        LocalTime.of(9, 20) to LocalTime.of(10, 5),
        LocalTime.of(10, 25) to LocalTime.of(11, 10),
        LocalTime.of(11, 15) to LocalTime.of(12, 0),
        LocalTime.of(13, 50) to LocalTime.of(14, 35),
        LocalTime.of(14, 40) to LocalTime.of(15, 25),
        LocalTime.of(15, 30) to LocalTime.of(16, 15),
        LocalTime.of(16, 30) to LocalTime.of(17, 15),
        LocalTime.of(17, 20) to LocalTime.of(18, 5),
        LocalTime.of(18, 30) to LocalTime.of(19, 15),
        LocalTime.of(19, 20) to LocalTime.of(20, 5),
        LocalTime.of(20, 10) to LocalTime.of(20, 55)
    )

    private const val MAX_PERIOD = 12
    private const val MAX_WEEK = 30
    private const val MAX_DEPTH = 6

    // ── 字段清洗与解析 ───────────────────────────────────────────────────────

    private fun clean(v: Any?): String? {
        if (v == null || v === JSONObject.NULL) return null
        val s = v.toString().replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        return s.takeIf { it.isNotEmpty() && it != "null" && it != "undefined" }
    }

    /** 按别名表取值（忽略大小写），取第一个非空。 */
    private fun pick(rec: JSONObject, field: String): Any? {
        val keys = rec.keys().asSequence().toList()
        for (alias in FIELD_ALIASES.getValue(field)) {
            val hit = keys.firstOrNull { it.equals(alias, ignoreCase = true) } ?: continue
            val value = rec.opt(hit)
            if (value != null && value !== JSONObject.NULL && value.toString().isNotEmpty()) return value
        }
        return null
    }

    private val CN_DIGITS = mapOf(
        '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '日' to 7, '天' to 7, '七' to 7
    )

    /** 「1」/「星期一」/「周日」→ 1..7。 */
    private fun parseWeekday(v: Any?): Int? {
        val s = clean(v) ?: return null
        s.toIntOrNull()?.takeIf { it in 1..7 }?.let { return it }
        val m = Regex("(?:星期|周|礼拜)?([一二三四五六日天七])").find(s) ?: return null
        return m.groupValues[1].firstOrNull()?.let { CN_DIGITS[it] }
    }

    /** 「0102」/「1-2」/「第3-4节」/「3」→ (起, 止)。 */
    private fun parsePeriods(v: Any?): Pair<Int, Int>? {
        val s = clean(v) ?: return null
        // 范围优先：「1-2」「第3-4节」
        val range = Regex("(\\d{1,2})\\s*[-~至到]\\s*(\\d{1,2})").find(s)
        val parsed: List<Int> = when {
            range != null -> listOf(range.groupValues[1].toInt(), range.groupValues[2].toInt())
            Regex("^\\d+$").matches(s) && s.length >= 4 && s.length % 2 == 0 ->
                // 「0102」「030405」按两位切
                s.chunked(2).map { it.toInt() }
            else -> Regex("\\d+").findAll(s).map { it.value.toInt() }.toList()
        }
        val valid = parsed.filter { it in 1..MAX_PERIOD }
        if (valid.isEmpty()) return null
        return Pair(valid.minOrNull()!!, valid.maxOrNull()!!)
    }

    /** 「1-16」「1,3,5-7」「1-16单」「2-8(双)周」→ 去重排序的周次数组。 */
    private fun parseWeeks(v: Any?): List<Int> {
        if (v is JSONArray) {
            return (0 until v.length()).mapNotNull { v.opt(it)?.toString()?.toIntOrNull() }
                .filter { it in 1..MAX_WEEK }.distinct().sorted()
        }
        val s = clean(v) ?: return emptyList()
        val weeks = mutableSetOf<Int>()
        for (part in s.split(Regex("[,，、;；\\s]+"))) {
            if (part.isEmpty()) continue
            val odd = part.contains("单")
            val even = part.contains("双")
            val m = Regex("(\\d+)\\s*(?:[-~至到]\\s*(\\d+))?").find(part) ?: continue
            val a = m.groupValues[1].toInt()
            val b = m.groupValues.getOrNull(2)?.toIntOrNull() ?: a
            for (w in minOf(a, b)..maxOf(a, b)) {
                if (odd && w % 2 == 0) continue
                if (even && w % 2 == 1) continue
                if (w in 1..MAX_WEEK) weeks.add(w)
            }
        }
        return weeks.sorted()
    }

    private fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKC).replace(Regex("\\s+"), "").lowercase()

    // ── 遍历 JSON 找记录 ─────────────────────────────────────────────────────

    /** 在任意嵌套 JSON 里递归找「同时有课程名和星期」的对象。 */
    private fun collectRecords(node: Any?, out: MutableList<JSONObject>, depth: Int = 0) {
        if (depth > MAX_DEPTH || node == null) return
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) collectRecords(node.opt(i), out, depth + 1)
            is JSONObject -> {
                if (pick(node, "name") != null && pick(node, "weekday") != null) {
                    out.add(node)
                    return
                }
                for (key in node.keys()) collectRecords(node.opt(key), out, depth + 1)
            }
        }
    }

    // ── 入口：解析教务 JSON ──────────────────────────────────────────────────

    /**
     * 解析教务响应 JSON 文本。输入是整学期课表响应（可能是数组、对象或深层嵌套），
     * 递归找上课记录，不依赖外层结构。坏记录只产生 warning 并跳过，不影响其余课程。
     */
    fun parse(jsonText: String): ParseResult {
        val root = runCatching { JSONArray(jsonText.trim()) }.getOrElse {
            // 顶层也可能是单个对象，包一层再试
            runCatching { JSONArray().put(JSONObject(jsonText.trim())) }.getOrElse {
                return ParseResult(emptyList(), listOf("不是有效的教务 JSON 数据"), 0)
            }
        }
        val records = mutableListOf<JSONObject>()
        collectRecords(root, records)
        if (records.isEmpty()) {
            return ParseResult(emptyList(), listOf("没有找到上课记录（需要同时含课程名与星期字段）"), 0)
        }

        val warnings = mutableListOf<String>()
        val courses = linkedMapOf<String, Course>()
        val teachersOf = mutableMapOf<String, MutableSet<String>>()

        records.forEachIndexed { index, rec ->
            val name = clean(pick(rec, "name"))
            val weekday = parseWeekday(pick(rec, "weekday"))
            val periods = parsePeriods(pick(rec, "periods"))
                ?: run {
                    val a = clean(pick(rec, "periodStart"))?.toIntOrNull()
                    val b = clean(pick(rec, "periodEnd"))?.toIntOrNull() ?: a
                    if (a != null && a in 1..MAX_PERIOD) a to maxOf(a, minOf(b ?: a, MAX_PERIOD)) else null
                }
            val weeks = parseWeeks(pick(rec, "weeks"))
            val label = name ?: "第 ${index + 1} 条"
            if (name == null) { warnings.add("$label：缺少课程名，已跳过"); return@forEachIndexed }
            if (weekday == null) { warnings.add("$label：缺少星期，已跳过"); return@forEachIndexed }
            if (periods == null) { warnings.add("$label：缺少节次，已跳过"); return@forEachIndexed }
            if (weeks.isEmpty()) {
                warnings.add("$label（星期$weekday 第${periods.first}-${periods.second}节）：没有读到周次，已跳过")
                return@forEachIndexed
            }

            val teacher = clean(pick(rec, "teacher"))
            val location = clean(pick(rec, "location"))?.take(30)
            val code = clean(pick(rec, "code"))
            val key = if (code != null) "code:${norm(code)}" else "${norm(name)}|${norm(teacher.orEmpty())}"
            val course = courses.getOrPut(key) { Course(key, name.take(30), null, null, emptyList()) }
            teacher?.split(Regex("[,，、;；/]"))
                ?.map { it.replace(Regex("[\\[(（【].*$"), "").trim() }
                ?.filter { it.isNotEmpty() }
                ?.let { names -> teachersOf.getOrPut(key) { mutableSetOf() }.addAll(names) }

            val existing = courses.getValue(key)
            val slot = existing.slots.find {
                it.weekday == weekday && it.periodStart == periods.first &&
                    it.periodEnd == periods.second && it.location == location
            }
            val newSlots = if (slot != null) {
                existing.slots.map { s ->
                    if (s === slot) s.copy(weeks = (s.weeks + weeks).distinct().sorted()) else s
                }
            } else {
                existing.slots + Slot(weekday, periods.first, periods.second, weeks, location)
            }
            courses[key] = existing.copy(slots = newSlots)
        }

        val finalCourses = courses.values.map { c ->
            val teachers = teachersOf[c.importKey].orEmpty().toList()
            var shown = teachers.joinToString("、")
            for (n in teachers.size - 1 downTo 1) {
                if (shown.length <= 20) break
                shown = teachers.take(n).joinToString("、") + "等"
            }
            val teacherText = shown.take(20).takeIf { it.isNotEmpty() }
            val slots = c.slots.sortedWith(compareBy<Slot> { it.weekday }.thenBy { it.periodStart })
            val rooms = slots.map { it.location }.distinct()
            val (courseLocation, finalSlots) = if (rooms.size == 1) {
                rooms.first() to slots.map { it.copy(location = null) }
            } else {
                null to slots
            }
            val kept = if (finalSlots.size > 10) {
                warnings.add("${c.name}：上课时间段超过 10 个，只保留前 10 个")
                finalSlots.take(10)
            } else finalSlots
            Course(c.importKey, c.name, teacherText, courseLocation, kept)
        }
        return ParseResult(finalCourses, warnings, records.size)
    }

    // ── 入口：展开成应用既有 Timetable ───────────────────────────────────────

    /**
     * 把解析结果按开学第 1 周周一展开成 [Timetable]（每节课一个 [Course] 实例）。
     *
     * 规则：第 w 周星期 d 的课，日期 = 开学周一 + (w-1)*7 + (d-1) 天；
     * 起止时刻取广工 12 节次表对应节次。产出的课表可直接喂给现有全部视图与提醒排程。
     *
     * @param weekOneMonday 开学第 1 周的周一；为 null 时返回空课表（调用方需先取到该日期）。
     */
    fun expandToTimetable(result: ParseResult, weekOneMonday: LocalDate?): Timetable {
        if (weekOneMonday == null) return Timetable(emptyList())
        val courses = mutableListOf<com.morecheck.data.Course>()
        for (course in result.courses) {
            for (slot in course.slots) {
                val startPeriod = PERIODS.getOrNull(slot.periodStart - 1) ?: continue
                val endPeriod = PERIODS.getOrNull(slot.periodEnd - 1) ?: continue
                for (week in slot.weeks) {
                    if (week < 1) continue
                    val date = weekOneMonday.plusDays((week - 1) * 7L + (slot.weekday - 1))
                    courses.add(
                        com.morecheck.data.Course(
                            summary = course.name,
                            location = slot.location ?: course.location.orEmpty(),
                            description = "",
                            periodText = "第${slot.periodStart} - ${slot.periodEnd}节",
                            teacher = course.teacher.orEmpty(),
                            start = LocalDateTime.of(date, startPeriod.first),
                            end = LocalDateTime.of(date, endPeriod.second)
                        )
                    )
                }
            }
        }
        return Timetable(courses)
    }
}
