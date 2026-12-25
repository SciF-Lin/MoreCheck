package com.morecheck.data.gdut

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * [GdutTimetableParser] 的纯 JVM 回归测试。
 *
 * 输入是模拟的教务 `getKbRq` JSON（拼音字段），验证：
 * 字段别名 / 中文星期 / 节次两种写法 / 单双周 / 同课多条合并 / 展开成具体日期。
 */
class GdutTimetableParserTest {

    /** 造一条教务原始记录。 */
    private fun rec(
        code: String = "1001",
        name: String = "数据结构",
        teacher: String = "张三,李四[主讲]",
        xq: Any = "1",
        jcdm: Any = "0102",
        zc: Any = "1-8",
        jxcdmc: String = "教3-205"
    ) = """{"kcdm":"$code","kcmc":"$name","teaxms":"$teacher","xq":${q(xq)}""" +
        ""","jcdm":${q(jcdm)},"zc":${q(zc)},"jxcdmc":"$jxcdmc"}"""

    private fun q(v: Any): String = if (v is Number) v.toString() else "\"$v\""

    @Test
    fun `解析拼音字段与节次周次`() {
        val json = """[ [ ${rec()} ], [] ]"""
        val result = GdutTimetableParser.parse(json)
        assertEquals(1, result.records)
        assertEquals(1, result.courses.size)
        val c = result.courses.first()
        assertEquals("数据结构", c.name)
        assertEquals("教3-205", c.location)
        assertTrue(c.teacher!!.contains("张三"))
        assertEquals(1, c.slots.size)
        assertEquals(1, c.slots[0].weekday)
        assertEquals(1, c.slots[0].periodStart)
        assertEquals(2, c.slots[0].periodEnd)
        assertEquals((1..8).toList(), c.slots[0].weeks)
    }

    @Test
    fun `中文星期与第几节写法`() {
        val json = """[ [ ${rec(xq = "星期三", jcdm = "第3-4节", zc = "1,3,5-7")} ], [] ]"""
        val c = GdutTimetableParser.parse(json).courses.first()
        assertEquals(3, c.slots[0].weekday)
        assertEquals(3, c.slots[0].periodStart)
        assertEquals(4, c.slots[0].periodEnd)
        assertEquals(listOf(1, 3, 5, 6, 7), c.slots[0].weeks)
    }

    @Test
    fun `单双周展开`() {
        val odd = GdutTimetableParser.parse("""[ [ ${rec(code = "A", zc = "1-8单")} ], [] ]""")
        assertEquals((1..8 step 2).toList(), odd.courses.first().slots[0].weeks)
        val even = GdutTimetableParser.parse("""[ [ ${rec(code = "B", zc = "2-8(双)周")} ], [] ]""")
        assertEquals((2..8 step 2).toList(), even.courses.first().slots[0].weeks)
    }

    @Test
    fun `同课同时间多条记录合并周次`() {
        val json = """[ [ ${rec(zc = "1-4")}, ${rec(zc = "5-8")} ], [] ]"""
        val result = GdutTimetableParser.parse(json)
        assertEquals(1, result.courses.size)
        assertEquals(1, result.courses.first().slots.size)
        assertEquals((1..8).toList(), result.courses.first().slots[0].weeks)
    }

    @Test
    fun `坏记录跳过只产生警告`() {
        // 这条有课程名和星期、但缺节次 —— 会被收集后跳过并产生警告
        val json = """[ [ ${rec(code = "A")}, {"kcmc":"无节次","xq":"1"} ], [] ]"""
        val result = GdutTimetableParser.parse(json)
        assertEquals(2, result.records)
        assertEquals(1, result.courses.size)
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun `展开成具体日期与节次时刻`() {
        // 开学第一周周一 = 2026-09-07
        val monday = LocalDate.of(2026, 9, 7)
        val json = """[ [ ${rec(xq = "1", jcdm = "0102", zc = "1,2")} ], [] ]"""
        val tt = GdutTimetableParser.expandToTimetable(GdutTimetableParser.parse(json), monday)
        assertEquals(2, tt.courses.size)
        val first = tt.sortedCourses.first()
        assertEquals(monday, first.date)
        assertEquals(LocalTime.of(8, 30), first.startTime)
        // 「0102」= 第 1-2 节，结束时刻取第 2 节的结束 10:05
        assertEquals(LocalTime.of(10, 5), first.endTime)
        assertEquals("第1 - 2节", first.periodText)
        // 第 2 周同一星期 = +7 天
        assertEquals(monday.plusWeeks(1), tt.sortedCourses[1].date)
    }

    @Test
    fun `缺开学周一时展开为空`() {
        val json = """[ [ ${rec()} ], [] ]"""
        assertEquals(0, GdutTimetableParser.expandToTimetable(
            GdutTimetableParser.parse(json), null
        ).courses.size)
    }
}
