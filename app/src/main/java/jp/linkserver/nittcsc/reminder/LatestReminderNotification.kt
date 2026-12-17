package jp.linkserver.nittcsc.reminder

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Issue #6「最新の通知のみ保持する」。
 *
 * 課題・予定・授業・登校前/下校前のリマインド通知だけを、同一の (tag, id) で
 * 上書き発行して最新1件に保つ。Live Updates（常駐）、モデルダウンロード、
 * アップデート転送、デバッグ通知は対象外で、従来のIDのまま発行する。
 *
 * 設定は端末ローカルの SharedPreferences に持つ（デフォルトON＝オプトアウト）。
 * 通知の表示密度は端末ごとの好みであり、Room の設定や
 * lessonNotificationConfigJson のように端末間同期される場所へは入れない。
 * そのため DB マイグレーションも同期ペイロードの変更も不要。
 */
internal object LatestReminderNotification {
    /** notify→owner保存と、owner判定→cancel を直列化し、同時配信時のowner競合を防ぐ。 */
    private val lock = Any()
    private const val PREFERENCES = "notification_display_settings"
    private const val KEY_KEEP_LATEST_ONLY = "keep_latest_reminder_notification_only"
    private const val KEY_LATEST_OWNER = "latest_reminder_notification_owner"

    /** 上書き用の固定タグ。タグ付きなので、既存のタグなし通知IDとは衝突しない。 */
    const val TAG = "latest_reminder_notification"
    const val ID = 0x4C4E4F31

    /** 単一化の対象チャンネル。ここに無いチャンネル（進捗・更新・デバッグ等）は触らない。 */
    val REMINDER_CHANNEL_IDS = setOf(
        "task_reminders",
        "plan_reminders",
        "lesson_start_notifications",
        "school_trip"
    )

    fun isEnabled(context: Context): Boolean =
        preferences(context).getBoolean(KEY_KEEP_LATEST_ONLY, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        synchronized(lock) {
            preferences(context).edit().putBoolean(KEY_KEEP_LATEST_ONLY, enabled).apply()
            if (enabled) pruneToNewestReminder(context)
        }
    }

    /**
     * リマインド通知を発行する。設定ON時は固定 (tag, id) で上書きし、
     * 旧版や設定OFF時代に残った別IDのリマインド通知も整理する。
     * 設定OFF時は従来の (tag, id) のまま発行する。
     *
     * [ownerKey] は「今表示中の最新通知がどのリマインドか」を覚えるためのキー。
     * 完了・削除時のキャンセルで、無関係な最新通知を消さないために使う。
     */
    fun notifyReminder(
        context: Context,
        ownerKey: String,
        originalTag: String?,
        originalId: Int,
        notification: Notification
    ): Boolean = synchronized(lock) {
        val appContext = context.applicationContext
        val manager = NotificationManagerCompat.from(appContext)
        if (!isEnabled(appContext)) {
            return if (originalTag == null) {
                manager.notifyIfAllowed(appContext, originalId, notification)
            } else {
                manager.notifyIfAllowed(appContext, originalTag, originalId, notification)
            }
        }
        // 別ownerの最新通知で上書きするときだけ再アラートさせる。付けたままだと
        // 2件目以降が無音で差し替わり「通知が来ない」ように見えるため。
        // 同一ownerの再投稿（Alarm直接配信＋フォールバックWorkerの二重投稿など）は
        // onlyAlertOnce を維持（無ければ付ける）し、同じ通知で2回鳴らさない。
        val storedOwner = currentStoredOwner(appContext, manager)
        notification.flags = if (shouldClearOnlyAlertOnce(storedOwner, ownerKey)) {
            notification.flags and Notification.FLAG_ONLY_ALERT_ONCE.inv()
        } else {
            notification.flags or Notification.FLAG_ONLY_ALERT_ONCE
        }
        val posted = manager.notifyIfAllowed(appContext, TAG, ID, notification)
        if (posted) {
            preferences(appContext).edit().putString(KEY_LATEST_OWNER, ownerKey).apply()
            pruneActiveReminders(appContext, keepTag = TAG, keepId = ID)
        }
        return posted
    }

    /**
     * リマインドのキャンセル。従来の (tag, id) に加え、表示中の最新通知が
     * このリマインドのものなら固定 (tag, id) も消す。設定をOFFに戻した後に
     * 残っている最新通知も対象になるよう、設定値では分岐しない。
     */
    fun cancelReminder(
        context: Context,
        ownerKey: String,
        originalTag: String?,
        originalId: Int,
        matchOwnerPrefix: Boolean = false
    ) {
        synchronized(lock) { cancelReminderLocked(context, ownerKey, originalTag, originalId, matchOwnerPrefix) }
    }

    private fun cancelReminderLocked(
        context: Context,
        ownerKey: String,
        originalTag: String?,
        originalId: Int,
        matchOwnerPrefix: Boolean
    ) {
        val appContext = context.applicationContext
        val manager = NotificationManagerCompat.from(appContext)
        if (originalTag == null) manager.cancel(originalId) else manager.cancel(originalTag, originalId)
        val storedOwner = currentStoredOwner(appContext, manager)
        if (latestOwnerMatches(storedOwner, ownerKey, matchOwnerPrefix)) {
            manager.cancel(TAG, ID)
            preferences(appContext).edit().remove(KEY_LATEST_OWNER).apply()
        }
    }

    /**
     * 表示中の最新通知のownerが [matches] に合うときだけ固定 (tag, id) を消す。
     * 元IDが分からない／多数ある掃除（機能OFF・休日化など）で、無関係な最新通知を
     * 消さずに最新IDへ追随するために使う。設定OFF時代の元ID通知は対象外。
     */
    fun cancelLatestReminderIf(context: Context, matches: (String) -> Boolean) {
        synchronized(lock) {
            val appContext = context.applicationContext
            val storedOwner = currentStoredOwner(
                appContext, NotificationManagerCompat.from(appContext)
            ) ?: return
            if (!matches(storedOwner)) return
            NotificationManagerCompat.from(appContext).cancel(TAG, ID)
            preferences(appContext).edit().remove(KEY_LATEST_OWNER).apply()
        }
    }

    /** 設定をONにした直後、表示中のリマインドを最新（postTime最大）の1件だけに整理する。 */
    private fun pruneToNewestReminder(context: Context) {
        val appContext = context.applicationContext
        val manager = NotificationManagerCompat.from(appContext)
        val reminders = runCatching { manager.activeNotifications }.getOrDefault(emptyList())
            .filter { isPrunableReminder(it.notification.channelId, it.isOngoing) }
        val newest = reminders.maxByOrNull { it.postTime } ?: return
        reminders.forEach { active ->
            if (active.tag != newest.tag || active.id != newest.id) {
                manager.cancel(active.tag, active.id)
            }
        }
        // 残した通知が固定 (tag, id) でなければ所有者は不明。次の発行で上書き・整理される。
        if (newest.tag != TAG || newest.id != ID) {
            preferences(appContext).edit().remove(KEY_LATEST_OWNER).apply()
        }
    }

    private fun pruneActiveReminders(context: Context, keepTag: String, keepId: Int) {
        val manager = NotificationManagerCompat.from(context)
        val active = runCatching { manager.activeNotifications }.getOrDefault(emptyList())
        active.forEach { status ->
            if (shouldCancelActiveReminder(
                    channelId = status.notification.channelId,
                    isOngoing = status.isOngoing,
                    tag = status.tag,
                    id = status.id,
                    keepTag = keepTag,
                    keepId = keepId
                )
            ) {
                manager.cancel(status.tag, status.id)
            }
        }
    }

    /**
     * 保存済みownerを、固定 (tag, id) の通知が実際に表示中である場合だけ有効とする。
     * setTimeoutAfter による自動消去やスワイプ消去ではownerが残るため、実在確認なしに
     * 同一owner判定へ使うと、次回の新規表示まで onlyAlertOnce で無音になってしまう。
     * 消えていることが確認できたownerはここで掃除する。実在確認自体に失敗した場合は
     * 従来通り保存値を信頼する（同一ownerの二重投稿で再アラートさせないため）。
     */
    private fun currentStoredOwner(
        appContext: Context,
        manager: NotificationManagerCompat
    ): String? {
        val storedOwner = preferences(appContext).getString(KEY_LATEST_OWNER, null)
        val effective = effectiveLatestOwner(storedOwner, latestNotificationActive(manager))
        if (storedOwner != null && effective == null) {
            preferences(appContext).edit().remove(KEY_LATEST_OWNER).apply()
        }
        return effective
    }

    /** 固定 (tag, id) の通知が表示中か。取得失敗時は null（不明）。 */
    private fun latestNotificationActive(manager: NotificationManagerCompat): Boolean? =
        runCatching {
            manager.activeNotifications.any { it.tag == TAG && it.id == ID }
        }.getOrNull()

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}

internal fun isPrunableReminder(channelId: String?, isOngoing: Boolean): Boolean =
    // Live Updates は lesson_start_notifications チャンネルの常駐通知。
    // リマインドで消すと進行中表示が壊れるため、常駐通知は常に対象外。
    !isOngoing && channelId in LatestReminderNotification.REMINDER_CHANNEL_IDS

internal fun shouldCancelActiveReminder(
    channelId: String?,
    isOngoing: Boolean,
    tag: String?,
    id: Int,
    keepTag: String,
    keepId: Int
): Boolean =
    isPrunableReminder(channelId, isOngoing) && !(tag == keepTag && id == keepId)

/**
 * 最新通知の上書きで onlyAlertOnce を外して再アラートさせてよいか。
 * 保存済みownerと異なる（または未保存）ときだけ true。同一ownerの再投稿は
 * Alarm＋フォールバック等の二重投稿とみなし、無音更新に留める。
 */
internal fun shouldClearOnlyAlertOnce(storedOwner: String?, ownerKey: String): Boolean =
    storedOwner != ownerKey

/**
 * 保存済みownerの有効値。固定通知が表示中でない（[latestActive] が false）ことが
 * 確認できた場合は、timeout自動消去・スワイプ消去で残ったownerとして無効化する。
 * 表示中（true）または実在確認失敗（null）の場合は保存値をそのまま使う。
 */
internal fun effectiveLatestOwner(storedOwner: String?, latestActive: Boolean?): String? =
    if (latestActive == false) null else storedOwner

internal fun latestOwnerMatches(storedOwner: String?, ownerKey: String, matchPrefix: Boolean): Boolean =
    storedOwner != null && if (matchPrefix) storedOwner.startsWith(ownerKey) else storedOwner == ownerKey
