package com.morecheck.reminder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「稍后提醒」触发时刻的纯 JVM 回归测试。
 *
 * 只测 [ReminderScheduler.snoozeTriggerAt]：`scheduleSnooze` 本身要碰
 * `AlarmManager`，JVM 单测跑不起来；而真正容易写错的是这段算术——
 * 乘 60 还是 60_000、边界值怎么夹取。把算术抽成纯函数就是为了能在这里钉住它。
 *
 * 时刻全部用绝对毫秒数表示，不依赖时区与当前时间，因此测试在任何机器上结果一致。
 */
class SnoozeTriggerTest {

    private val base = 1_700_000_000_000L

    @Test
    fun `分钟数按 60 秒换算`() {
        assertEquals(base + 30L * 60_000L, ReminderScheduler.snoozeTriggerAt(base, 30))
        assertEquals(base + 10L * 60_000L, ReminderScheduler.snoozeTriggerAt(base, 10))
        assertEquals(base + 60L * 60_000L, ReminderScheduler.snoozeTriggerAt(base, 60))
    }

    @Test
    fun `零与负数按 1 分钟处理`() {
        // 排一个"立刻触发"的闹钟等于没推迟，还会让通知栏闪一下。
        assertEquals(base + 60_000L, ReminderScheduler.snoozeTriggerAt(base, 0))
        assertEquals(base + 60_000L, ReminderScheduler.snoozeTriggerAt(base, -5))
    }

    @Test
    fun `超过上限按一天封顶`() {
        val capped = base + ReminderScheduler.MAX_SNOOZE_MINUTES.toLong() * 60_000L
        assertEquals(capped, ReminderScheduler.snoozeTriggerAt(base, ReminderScheduler.MAX_SNOOZE_MINUTES))
        assertEquals(capped, ReminderScheduler.snoozeTriggerAt(base, ReminderScheduler.MAX_SNOOZE_MINUTES + 600))
    }

    @Test
    fun `默认档位落在合法区间内`() {
        // 默认值若被改成非法档位，设置页的"恢复默认"会选不回去——这里顺手钉住。
        assertTrue(
            com.morecheck.data.SettingsRepository.DEFAULT_SNOOZE_MINUTES in
                com.morecheck.data.SettingsRepository.SNOOZE_OPTIONS
        )
    }
}
