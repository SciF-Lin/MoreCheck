package com.morecheck.ui.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.morecheck.data.Course
import com.morecheck.data.Timetable
import com.morecheck.util.weekdayLabel
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.max

/**
 * 整周课表网格（仿 CheckInMate 最新版「整周」形态）。
 *
 * 与旧版「日期条 + 单日列表」互补：这里把一周七天按节次铺成网格，
 * 日期头与课程列放在**同一个横向滚动容器**里，共用列宽，滚动后不会错位。
 * 同一天时间重叠的课横向并排，不再互相盖住；第 4/5 节与第 8/9 节之间
 * 留一段长课间空白，复现纸面课表的阅读节奏。
 *
 * 数据源仍是 MoreCheck 的 [Timetable]（静态 ICS），节次从 `periodText`
 * 解析；解析失败时按课程开始时间回退到最近的节次，保证任何素材都能画出来。
 */
@Composable
internal fun TimetableWeekBoard(
    timetable: Timetable?,
    weekStart: LocalDate,
    today: LocalDate,
    selectedDate: LocalDate?,
    renderTick: Int,
    onDateSelect: (LocalDate) -> Unit,
    onOpenCourse: (Course) -> Unit
) {
    val days = remember(weekStart) { (0L..6L).map { weekStart.plusDays(it) } }
    val scroll = rememberScrollState()
    val now = remember(today, renderTick) { LocalTime.now() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
            Column {
                // 日期头：与下方网格共享 92dp 列宽，滚动时逐列对齐。
                Row(Modifier.height(64.dp)) {
                    Box(Modifier.width(AXIS_WIDTH))
                    days.forEach { date ->
                        val selected = date == selectedDate
                        val isToday = date == today
                        val hasClass = remember(timetable, date) {
                            timetable?.hasCoursesOn(date) == true
                        }
                        Column(
                            modifier = Modifier
                                .width(COLUMN_WIDTH)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    else Color.Transparent
                                )
                                .clickable { onDateSelect(date) }
                                .padding(vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = date.weekdayLabel().takeLast(1),
                                fontSize = 11.sp,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${date.dayOfMonth}",
                                fontSize = 16.sp,
                                fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface
                            )
                            Box(
                                Modifier
                                    .padding(top = 2.dp)
                                    .height(4.dp)
                                    .width(4.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(
                                        if (hasClass) MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                                        else Color.Transparent
                                    )
                            )
                        }
                    }
                }

                // 节次轴 + 七天的课程列。
                Row {
                    Column(Modifier.width(AXIS_WIDTH)) {
                        repeat(PERIOD_TIMES.size) { index ->
                            Column(
                                Modifier
                                    .height(periodOffset(index + 1) - periodOffset(index))
                                    .fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "${index + 1}",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = PERIOD_TIMES[index].first.format(HH_MM),
                                    fontSize = 8.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                )
                                Text(
                                    text = PERIOD_TIMES[index].second.format(HH_MM),
                                    fontSize = 8.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                    days.forEach { date ->
                        DayColumn(
                            courses = remember(timetable, date) {
                                timetable?.coursesOn(date).orEmpty()
                            },
                            isToday = date == today,
                            isSelected = date == selectedDate,
                            now = now,
                            onOpenCourse = onOpenCourse
                        )
                    }
                }
            }
        }
    }
}

private val ROW_HEIGHT = 52.dp
private val AXIS_WIDTH = 42.dp
private val COLUMN_WIDTH = 92.dp
/** 第 4/5 节与第 8/9 节之间的长课间，在网格上留白而不是硬挤在一起。 */
private val BREAK_GAP = 8.dp

private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** 本校课表节次时刻。ICS 里的时间与这组时刻一致，用于画时刻线与回退定位。 */
private val PERIOD_TIMES: List<Pair<LocalTime, LocalTime>> = listOf(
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

private fun periodOffset(index: Int): Dp =
    ROW_HEIGHT * index + (if (index > 4) BREAK_GAP else 0.dp) + (if (index > 8) BREAK_GAP else 0.dp)

@Composable
private fun DayColumn(
    courses: List<Course>,
    isToday: Boolean,
    isSelected: Boolean,
    now: LocalTime,
    onOpenCourse: (Course) -> Unit
) {
    val blocks = remember(courses) { placeCourses(courses) }
    val line = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.32f)
    Box(
        Modifier
            .width(COLUMN_WIDTH)
            .height(periodOffset(PERIOD_TIMES.size))
            .background(
                when {
                    isSelected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.035f)
                    isToday -> MaterialTheme.colorScheme.primary.copy(alpha = 0.018f)
                    else -> Color.Transparent
                }
            )
    ) {
        Column(Modifier.fillMaxSize()) {
            repeat(PERIOD_TIMES.size) { index ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(periodOffset(index + 1) - periodOffset(index))
                        .border(0.5.dp, line)
                )
            }
        }
        // 今天的当前时刻线：一眼看出"现在在上第几节"。
        if (isToday) {
            val index = PERIOD_TIMES.indexOfFirst { now < it.second }
                .let { if (it < 0) PERIOD_TIMES.lastIndex else it }
            val period = PERIOD_TIMES[index]
            val span = (period.second.toSecondOfDay() - period.first.toSecondOfDay()).coerceAtLeast(1)
            val fraction = ((now.toSecondOfDay() - period.first.toSecondOfDay()).toFloat() / span)
                .coerceIn(0f, 1f)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .offset(y = periodOffset(index) + ROW_HEIGHT * fraction)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.65f))
            )
        }
        blocks.forEach { placed ->
            val top = periodOffset(placed.start - 1) + 2.dp
            val height = periodOffset(placed.end) - periodOffset(placed.start - 1) - 4.dp
            val width = (COLUMN_WIDTH - 8.dp) / placed.columns
            CourseBlock(
                course = placed.course,
                modifier = Modifier
                    .width(width)
                    .height(height)
                    .offset(x = 4.dp + width * placed.column, y = top)
                    .clickable { onOpenCourse(placed.course) }
            )
        }
    }
}

@Composable
private fun CourseBlock(course: Course, modifier: Modifier) {
    val base = courseColorOf(course.summary)
    val tint = lerp(base, MaterialTheme.colorScheme.surface, 0.76f)
    val text = if (tint.luminance() < 0.45f) Color.White else Color.Black.copy(alpha = 0.86f)
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(tint)
            .border(1.dp, base.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
            .padding(horizontal = 4.dp, vertical = 3.dp)
    ) {
        Column {
            Text(
                text = course.summary,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = text,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 12.sp
            )
            if (course.location.isNotBlank()) {
                Text(
                    text = course.location,
                    fontSize = 8.sp,
                    color = text.copy(alpha = 0.75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private data class Placed(val course: Course, val start: Int, val end: Int, val column: Int, val columns: Int)

/** 从 `第X - Y节` 取节次；缺字段时按开始/结束时刻回退到最近的节次。 */
private fun periodRangeOf(course: Course): Pair<Int, Int> {
    val match = Regex("""第\s*(\d+)\s*-\s*(\d+)\s*节""").find(course.periodText)
        ?: Regex("""第\s*(\d+)\s*节""").find(course.periodText)
    if (match != null) {
        val start = match.groupValues[1].toIntOrNull()
        val endRaw = match.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
            ?: match.groupValues[1]
        val end = endRaw.toIntOrNull()
        if (start != null && end != null && start in 1..PERIOD_TIMES.size && end in start..PERIOD_TIMES.size) {
            return start to end
        }
    }
    val start = PERIOD_TIMES.indexOfFirst { course.startTime < it.second }
        .let { if (it < 0) PERIOD_TIMES.lastIndex else it } + 1
    val end = PERIOD_TIMES.indexOfFirst { course.endTime <= it.second }
        .let { if (it < 0) PERIOD_TIMES.lastIndex else it } + 1
    return start to max(start, end)
}

/** 与当前簇相交的课并排显示；不重叠的课复用同一列。 */
private fun placeCourses(courses: List<Course>): List<Placed> {
    if (courses.isEmpty()) return emptyList()
    val sorted = courses.map { course ->
        val (start, end) = periodRangeOf(course)
        Triple(course, start, end)
    }.sortedBy { it.second }
    val result = ArrayList<Placed>()
    var index = 0
    while (index < sorted.size) {
        var clusterEnd = sorted[index].third
        var end = index + 1
        while (end < sorted.size && sorted[end].second <= clusterEnd) {
            clusterEnd = max(clusterEnd, sorted[end].third)
            end++
        }
        val cluster = sorted.subList(index, end)
        val columns = IntArray(cluster.size)
        var columnCount = 1
        cluster.forEachIndexed { i, item ->
            var col = 0
            while ((0 until i).any { j ->
                columns[j] == col && cluster[j].third >= item.second && item.third >= cluster[j].third
            }) {
                col++
            }
            columns[i] = col
            columnCount = max(columnCount, col + 1)
        }
        cluster.forEachIndexed { i, item ->
            result += Placed(item.first, item.second, item.third, columns[i], columnCount)
        }
        index = end
    }
    return result
}
