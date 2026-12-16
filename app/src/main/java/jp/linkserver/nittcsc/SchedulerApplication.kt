package jp.linkserver.nittcsc

import android.app.Application
import jp.linkserver.nittcsc.calendar.CalendarDayOverrideCoordinator
import jp.linkserver.nittcsc.reminder.NotificationScheduleCoordinator
import jp.linkserver.nittcsc.sync.CloudFileSyncManager

class SchedulerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Issue #4: 設定・信号キャッシュを読み込み、定期確認を用意する。
        CalendarDayOverrideCoordinator.start(this)
        NotificationScheduleCoordinator.start(this)
        // アラーム/Worker起動のプロセスでもDB変更監視と定期同期を有効にする（即時同期はしない）。
        CloudFileSyncManager.ensureBackgroundSync(this)
    }
}
