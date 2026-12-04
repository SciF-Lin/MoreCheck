package com.morecheck.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.morecheck.di.AppContainer
import com.morecheck.di.appContainer
import com.morecheck.ui.widget.WidgetRefresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * 通知栏两个按钮的接收器，以及「稍后提醒」到点后的重发入口。
 *
 * ## 为什么需要这个类
 *
 * 提醒通知此前只有一个点击行为：拉起 App 回到主页，用户还得自己找到那个任务、
 * 再点一次圆圈。对一个「一天要打卡五六件事」的工具来说，最高频的动作却要经过
 * 三次点击，这是通知链路里最后一段没打通的路。
 *
 * 现在通知上直接给出两个动作：
 * - **[ACTION_CHECK_IN]「完成打卡」**：不打开界面，直接写今天的记录；
 * - **[ACTION_SNOOZE]「稍后提醒」**：现在没空，推迟到 `SettingsRepository.reminderSnoozeMinutes`
 *   之后再弹一次（到点由 [ACTION_SNOOZE_FIRE] 重发）。
 *
 * ## 为什么写入走 `TaskRepository.checkIn` 而不是像小组件那样直接写 DAO
 *
 * 小组件（`WidgetCheckInReceiver`）直接调 DAO 是历史写法；本接收器跑在**完整进程**
 * 里，容器齐备，走仓库才能保证 `updatedAt` 被刷新、云同步的 LWW 裁决正确。
 * 仓库层的不变式（"改一行就刷新时间戳"）应该只有一处实现。
 *
 * ## 与 `ReminderReceiver` 的分工
 *
 * [ReminderReceiver] 管**时间到了**（闹钟触发、判断要不要发）；本类管**用户点了**
 * （动作触发、执行用户意图）。两者都不做对方的判断：本类不重算提醒时刻，
 * [ReminderReceiver] 也不处理按钮。
 *
 * ## `goAsync` 纪律
 *
 * 与 [ReminderReceiver] 相同：`onReceive` 在主线程，读写数据库与 DataStore 都必须
 * 离开主线程，所以 `goAsync()` + `try/finally { finish() }`，任何分支都不漏。
 */
class ReminderActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val taskId = intent.getLongExtra(EXTRA_TASK_ID, -1L)
        if (taskId <= 0L) return

        val pendingResult = goAsync()
        val container = context.appContainer
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    ACTION_CHECK_IN -> checkInFromNotification(container, appContext, taskId)
                    ACTION_SNOOZE -> snooze(container, taskId)
                    ACTION_SNOOZE_FIRE -> repostAfterSnooze(container, taskId)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    /**
     * 「完成打卡」：落一条今天的记录，然后把这条任务的通知全部撤掉。
     *
     * 撤通知是必须的——不撤的话通知栏还挂着「该打卡啦」，用户下拉看到的是一句
     * 已经过时的话，点进去才发现已经打过了，观感像"点了没生效"。
     *
     * 顺带刷新桌面小组件、触发一次轻量云推送（与主页打卡同一条路径），
     * 否则从通知打的卡要等到下次打开 App 才在小组件上体现。
     */
    private suspend fun checkInFromNotification(
        container: AppContainer,
        appContext: Context,
        taskId: Long
    ) {
        // 任务可能在通知发出之后被删掉：那就只撤通知，不写一条指向不存在任务的记录
        // （记录表有外键，硬写会抛 SQLiteConstraintException）。
        val task = container.taskRepository.getTask(taskId)
        if (task != null) {
            container.taskRepository.checkIn(taskId)
        }
        container.notificationHelper.cancelReminder(taskId)
        container.reminderScheduler.cancelFollowUp(taskId)
        if (task != null) {
            WidgetRefresh.refreshAllNow(appContext)
            container.cloudSyncRepository.pushAfterCheckIn()
        }
    }

    /**
     * 「稍后提醒」：撤掉当前通知与待触发的补推，排一个一次性闹钟。
     *
     * 撤补推的理由见 [ReminderScheduler.cancelFollowUp]：两条链路的延迟可能相同，
     * 不撤就会在同一分钟弹两条。
     */
    private suspend fun snooze(container: AppContainer, taskId: Long) {
        val minutes = container.settingsRepository.reminderSnoozeMinutes.first()
        container.notificationHelper.cancelReminder(taskId)
        container.reminderScheduler.cancelFollowUp(taskId)
        container.reminderScheduler.scheduleSnooze(taskId, minutes)
    }

    /**
     * 「稍后提醒」到点：条件满足才重发，否则安静收场。
     *
     * 三个跳过条件与补推（[ReminderReceiver] 的 `handleFollowUp`）同口径：
     * 任务已删除 / 已暂停或归档 / 今天已经打卡。推迟期间用户完全可能自己打完了卡，
     * 这时再提醒一次就是纯打扰。
     *
     * ## 为什么不判静默时段
     *
     * 静默时段是「系统不要主动打扰我」，而稍后提醒是**用户自己点的**推迟。
     * 用户 21:50 点「稍后 30 分钟」，意思就是 22:20 要收到——他明确表达过意图，
     * 此时按静默时段把通知吞掉，等于把用户的主动请求当成骚扰。
     * 若用户真的不想被吵，他可以不点稍后、或者关掉通知总开关。
     */
    private suspend fun repostAfterSnooze(container: AppContainer, taskId: Long) {
        val task = container.taskRepository.getTask(taskId) ?: return
        if (task.paused || task.archived) return
        val today = LocalDate.now()
        val alreadyChecked = container.taskRepository
            .getRecordsBetween(today, today)
            .any { it.taskId == taskId }
        if (alreadyChecked) return
        container.notificationHelper.showReminder(
            taskId = task.id,
            taskName = task.name,
            icon = task.icon,
            snoozed = true
        )
    }

    companion object {
        /** 通知上「完成打卡」按钮的动作。 */
        const val ACTION_CHECK_IN = "com.morecheck.reminder.ACTION_NOTIFICATION_CHECK_IN"

        /** 通知上「稍后提醒」按钮的动作。 */
        const val ACTION_SNOOZE = "com.morecheck.reminder.ACTION_NOTIFICATION_SNOOZE"

        /** 稍后闹钟到点：重发提醒。由 [ReminderScheduler.scheduleSnooze] 投递。 */
        const val ACTION_SNOOZE_FIRE = "com.morecheck.reminder.ACTION_SNOOZE_FIRE"

        /** 目标任务的 id，三个动作共用。 */
        const val EXTRA_TASK_ID = "extra_task_id"
    }
}
