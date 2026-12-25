package com.morecheck.data.gdut

import org.json.JSONArray

/**
 * 教务业务请求（移植自 gdut-help 的 `jw.ts`），全部走 [GdutAuthClient.request] 统一网关。
 *
 * 只做三件事：取学期列表、取整学期课表 JSON、取开学第 1 周周一的日期。
 * 解析成 [GdutTimetableParser.ParseResult] / Timetable 的逻辑在 [GdutTimetableParser]，
 * 这里刻意保持薄——"请求"与"解析"分离，与项目既有分层（Repository / Parser）一致。
 */
class JwRepository(private val auth: GdutAuthClient) {

    /**
     * 教务可选学期 + 当前学期。
     *
     * GET `/xsgrkbcx!getXsgrbkList.action`，从 `<select id="xnxqdm">` 里抠 option。
     * 找不到 select 视为未登录（[GdutAuthClient.GdutAuthRequired]）。
     */
    suspend fun semesters(): Pair<List<GdutTimetableParser.Semester>, GdutTimetableParser.Semester?> {
        val html = auth.request("/xsgrkbcx!getXsgrbkList.action").replace(Regex("\\s+"), " ")
        val select = Regex("<select[^>]*id=[\"']xnxqdm[\"'][^>]*>(.*?)</select>", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: throw GdutAuthClient.GdutAuthRequired("未找到学期列表，可能未登录")
        val list = mutableListOf<GdutTimetableParser.Semester>()
        var current: GdutTimetableParser.Semester? = null
        for (m in Regex("<option([^>]*)>([^<]*)", RegexOption.IGNORE_CASE).findAll(select)) {
            val attrs = m.groupValues[1]
            val code = Regex("value=[\"'](\\d{6})[\"']", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1) ?: continue
            val name = m.groupValues[2].trim()
            val semester = GdutTimetableParser.Semester(code, name)
            list.add(semester)
            if (attrs.contains("selected", ignoreCase = true)) current = semester
        }
        return list to (current ?: list.firstOrNull())
    }

    /** 整学期课表原始 JSON 文本（交给 [GdutTimetableParser.parse]）。 */
    suspend fun timetableJson(semesterCode: String): String {
        val text = auth.request("/xsgrkbcx!getKbRq.action?xnxqdm=${enc(semesterCode)}")
        // 必须是合法 JSON 数组，否则视为未登录（参考项目同口径）。
        runCatching { JSONArray(text) }.getOrElse { throw GdutAuthClient.GdutAuthRequired("课表响应异常，请重新登录") }
        return text
    }

    /**
     * 开学第 1 周周一的日期（YYYY-MM-DD）。
     *
     * 带 `zc=1` 查询时响应的第二个数组是每天日期 `[{xqmc,rq}]`，取 xqmc==='1'（周一）的 rq。
     * 拿不到返回 null（调用方按"未校准"处理，UI 给出提示）。
     */
    suspend fun weekOneMonday(semesterCode: String): String? {
        val text = auth.request("/xsgrkbcx!getKbRq.action?xnxqdm=${enc(semesterCode)}&zc=1")
        return runCatching {
            val json = JSONArray(text)
            val days = json.optJSONArray(1) ?: return@runCatching null
            for (i in 0 until days.length()) {
                val d = days.optJSONObject(i) ?: continue
                if (d.optString("xqmc") == "1") {
                    val rq = d.optString("rq")
                    if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(rq)) return@runCatching rq
                }
            }
            null
        }.getOrNull()
    }

    /** 一次拉取的完整结果：课表 + 开学周一 + 学期名。 */
    data class FetchResult(
        val timetable: com.morecheck.data.Timetable,
        val parse: GdutTimetableParser.ParseResult,
        val weekOneMonday: String?,
        val semesterName: String
    )

    /** 组合上述请求，按某学期拉一份可直接展示的课表。 */
    suspend fun fetch(semester: GdutTimetableParser.Semester): FetchResult {
        val json = timetableJson(semester.code)
        val parse = GdutTimetableParser.parse(json)
        val mondayText = runCatching { weekOneMonday(semester.code) }.getOrNull()
        val monday = mondayText?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
        val timetable = GdutTimetableParser.expandToTimetable(parse, monday)
        return FetchResult(timetable, parse, mondayText, semester.name)
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
