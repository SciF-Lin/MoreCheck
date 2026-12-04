package com.morecheck.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.morecheck.data.CheckTask
import com.morecheck.data.TaskRepository
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Schedules exact daily reminder alarms. Uses setExactAndAllowWhileIdle on
 * Android 12+ (falling back to inexact when the exact-alarm permission is not
 * granted) and re-arms the next occurrence after each firing.
 */
class ReminderScheduler(
    private val context: Context,
    private val repository: TaskRepository,
    @Suppress("unused") private val notificationHelper: NotificationHelper
) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    suspend fun schedule(task: CheckTask) {
        cancel(task.id)
        val time = task.reminderTime ?: return
        val triggerAt = nextTriggerMillis(time) ?: return
        setExact(triggerAt, pendingIntentFor(task.id))
    }

    suspend fun rescheduleAll() {
        repository.tasks.first().forEach { task ->
            if (task.reminderTime != null) schedule(task)
        }
    }

    fun cancel(taskId: Long) {
        alarmManager.cancel(pendingIntentFor(taskId))
    }

    /** Re-arm after a reminder has fired. */
    fun scheduleNext(taskId: Long, time: String) {
        val triggerAt = nextTriggerMillis(time) ?: return
        setExact(triggerAt, pendingIntentFor(taskId))
    }

    /**
     * 主提醒发出后，排一个「漏打卡补推」的一次性闹钟。
     *
     * 复用 [setExact] 的精确闹钟实现，只是触发时刻改成「当前 + minutes 分钟」
     * （而不是像每日提醒那样算下一个 HH:mm）。到点仍投递给 [ReminderReceiver]，
     * 由它带 [ReminderReceiver.EXTRA_FOLLOWUP] 的分支判断是否真要补发通知——
     * 因此无需新增 BroadcastReceiver，也不必动 Manifest。
     */
    fun scheduleFollowUp(taskId: Long, minutes: Int) {
        val triggerAt = System.currentTimeMillis() + minutes.toLong() * 60_000L
        setExact(triggerAt, followUpPendingIntentFor(taskId))
    }

    /**
     * 「稍后提醒」：用户点了通知上的按钮，推迟一段时间再弹一次。
     *
     * 与补推（[scheduleFollowUp]）的区别只在**投递目标与语义**：补推回到
     * [ReminderReceiver]，由它判断「今天是否已打卡」再决定要不要发；
     * 稍后则回到 [ReminderActionReceiver]，走同一套判断但文案是「说好的再提醒你」。
     * 两者都复用 [setExact]，因此同样受精确闹钟权限影响（无权限时退化为非精确）。
     *
     * **不在这里做「是否已打卡」判断**：排闹钟时用户显然还没打卡（他刚点了稍后），
     * 判断留到触发那一刻才有意义——中间这半小时他完全可能自己打完卡。
     */
    fun scheduleSnooze(taskId: Long, minutes: Int) {
        setExact(snoozeTriggerAt(System.currentTimeMillis(), minutes), snoozePendingIntentFor(taskId))
    }

    /**
     * 撤掉某任务尚未触发的「漏打卡补推」闹钟。
     *
     * 两个调用点：用户点了「稍后提醒」、以及用户已经打完卡。
     *
     * 前者是因为补推与稍后可能撞在同一时刻（补推延迟 30 分钟 + 稍后 30 分钟），
     * 不撤的话半小时后两条通知一起弹，用户会以为是重复推送。
     * 后者是省一次无谓的唤醒——补推自己也会查「今天是否已打卡」，但那要等闹钟响。
     *
     * 撤一个不存在的闹钟是空操作，`PendingIntent` 不存在时 `cancel` 同样安全。
     */
    fun cancelFollowUp(taskId: Long) {
        alarmManager.cancel(followUpPendingIntentFor(taskId))
    }

    private fun pendingIntentFor(taskId: Long): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = "com.morecheck.reminder.ACTION_REMINDER"
            putExtra(ReminderReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * 补推专用 PendingIntent。
     *
     * 与主提醒的 [pendingIntentFor] 用**不同的 action 和 requestCode**：
     * getBroadcast 的判等不看 extras，只比 action / class / requestCode，
     * 若两者相同，FLAG_UPDATE_CURRENT 会让后排的补推把主提醒闹钟的 extras
     * 覆盖掉（或反过来），两个闹钟就串了。两者独立后，主闹钟的每日续排与
     * 一次性补推互不影响。
     */
    private fun followUpPendingIntentFor(taskId: Long): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_FOLLOWUP
            putExtra(ReminderReceiver.EXTRA_TASK_ID, taskId)
            putExtra(ReminderReceiver.EXTRA_FOLLOWUP, true)
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.toInt() + FOLLOWUP_REQUEST_CODE_OFFSET,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * 「稍后提醒」专用 PendingIntent。
     *
     * 与主提醒、补推各用一套 action + requestCode（理由同 [followUpPendingIntentFor]）：
     * 三条链路的 extras 不能互相覆盖，否则「点了稍后」会变成「重排了明天的提醒」。
     */
    private fun snoozePendingIntentFor(taskId: Long): PendingIntent {
        val intent = Intent(context, ReminderActionReceiver::class.java).apply {
            action = ReminderActionReceiver.ACTION_SNOOZE_FIRE
            putExtra(ReminderActionReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.toInt() + SNOOZE_REQUEST_CODE_OFFSET,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun setExact(triggerAtMillis: Long, pi: PendingIntent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        } else {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        }
    }

    private fun nextTriggerMillis(time: String): Long? {
        val parsed = runCatching { LocalTime.parse(time) }.getOrNull() ?: return null
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        var trigger = ZonedDateTime.of(LocalDate.now(zone), parsed, zone)
        if (!trigger.isAfter(now)) {
            trigger = trigger.plusDays(1)
        }
        return trigger.toInstant().toEpochMilli()
    }

    companion object {
        /** 补推 PendingIntent 的 requestCode 偏移，与主提醒的 taskId 错开。 */
        const val FOLLOWUP_REQUEST_CODE_OFFSET = 500_000

        /** 「稍后提醒」PendingIntent 的 requestCode 偏移，与上面两个都错开。 */
        const val SNOOZE_REQUEST_CODE_OFFSET = 700_000

        /** 「稍后提醒」的合法上限：一天。超过一天的推迟等于放弃这次提醒。 */
        const val MAX_SNOOZE_MINUTES = 24 * 60

        /**
         * 计算「稍后提醒」的触发时刻（epoch 毫秒）。
         *
         * 抽成 companion 里的纯函数只为**可单测**：`scheduleSnooze` 本身要碰
         * AlarmManager，JVM 单测跑不起来，而"加几分钟"这种算术恰恰是最容易写错
         * （乘 60 还是 60_000、minutes 为 0 或负数）的地方。
         *
         * 下限 1 分钟、上限 [MAX_SNOOZE_MINUTES]：调用方传 0 或负数时不排一个
         * "立刻触发"的闹钟（那等于没推迟，还会在通知栏闪一下），传超大值时也不至于
         * 排到几个月后。
         */
        fun snoozeTriggerAt(nowMillis: Long, minutes: Int): Long =
            nowMillis + minutes.coerceIn(1, MAX_SNOOZE_MINUTES).toLong() * 60_000L
    }
}
