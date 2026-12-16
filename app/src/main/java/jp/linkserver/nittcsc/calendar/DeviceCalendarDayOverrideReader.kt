package jp.linkserver.nittcsc.calendar

import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import jp.linkserver.nittcsc.data.CalendarDayOverrideStore
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.CalendarDayOverrideConfig
import jp.linkserver.nittcsc.logic.CalendarDaySignal
import jp.linkserver.nittcsc.logic.CalendarEventSnapshot
import java.time.LocalDate
import java.time.ZoneId

/**
 * Issue #4: 端末カレンダー（CalendarContract）から登校日/休日の信号を読む。
 *
 * Google カレンダーは、端末の Google アカウント同期が有効で Google カレンダー
 * アプリ等に表示されているカレンダーであれば CalendarContract 経由で読める。
 * そのため Google API 用の OAuth クライアントや秘密情報は不要で、オフラインでも
 * 動作する。逆に「端末へ同期されていない Google カレンダー」は読めないので、
 * 設定画面でその旨を案内する（直接 API 連携は別途 OAuth が必要）。
 *
 * - AndroidManifest には既に READ_CALENDAR / WRITE_CALENDAR 宣言がある。
 *   本機能が要求するのは READ_CALENDAR のみ。
 * - 呼び出しは IO スレッド / WorkManager から行うこと（ContentResolver クエリ）。
 * - アプリ自身が書き込んだ授業・課題・予定イベントは
 *   [CalendarDayOverride.isAppCreatedEvent] で除外する（自己判定ループ防止）。
 * - 表示中（VISIBLE=1）のカレンダーだけを対象にする。非表示にした共有
 *   カレンダーの「休日」等で誤判定しないため。
 */
class DeviceCalendarDayOverrideReader(private val context: Context) {

    fun hasPermission(): Boolean = CalendarDayOverrideStore.hasReadPermission(context)

    /**
     * [from] から [to]（両端含む）の信号を読む。
     *
     * 戻り値が null の場合は「読めていない」（機能無効・権限なし・失敗）。
     * 呼び出し側は null を空マップと区別し、従来判定へフォールバックすること。
     * 空マップは「読めたが該当予定なし」であり、土曜は休みになる。
     */
    fun readSignals(
        from: LocalDate,
        to: LocalDate,
        config: CalendarDayOverrideConfig,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Map<LocalDate, CalendarDaySignal>? {
        if (!config.enabled || !hasPermission() || to.isBefore(from)) return null

        return try {
            val visibleCalendarIds = visibleCalendarIds() ?: return null
            val events = readInstances(from, to, zone, visibleCalendarIds) ?: return null
            CalendarDayOverride.signalsByDate(events, config, zone)
        } catch (e: SecurityException) {
            // 権限が途中で取り消された場合。フォールバックへ倒す。
            null
        } catch (e: Exception) {
            // プロバイダ異常等でアプリを落とさない。呼び出し側で警告表示する。
            null
        }
    }

    /** 表示中のカレンダーID集合。取得失敗時は null（＝読めていない）。 */
    private fun visibleCalendarIds(): Set<Long>? {
        val cursor = context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.VISIBLE} = 1",
            null,
            null,
        ) ?: return null
        return cursor.use {
            buildSet {
                while (it.moveToNext()) add(it.getLong(0))
            }
        }
    }

    private fun readInstances(
        from: LocalDate,
        to: LocalDate,
        zone: ZoneId,
        visibleCalendarIds: Set<Long>,
    ): List<CalendarEventSnapshot>? {
        // Instances は繰り返し予定を展開してくれる。範囲は URI に埋める。
        // 終日予定は UTC 0時で返るため、範囲の前後を1日ずつ広げて取りこぼしを防ぐ
        // （範囲外の日付の信号はオーバーレイ側で期間外として無視される）。
        val beginMillis = from.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val endMillis = to.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, beginMillis)
        ContentUris.appendId(uriBuilder, endMillis)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Events.CALENDAR_ID,
            CalendarContract.Events.DESCRIPTION,
            CalendarContract.Events.CUSTOM_APP_PACKAGE,
            CalendarContract.Events.CUSTOM_APP_URI,
        )

        val cursor = context.contentResolver.query(
            uriBuilder.build(),
            projection,
            // 削除済み（同期で消えた）予定を信号にしない。
            "deleted = 0",
            null,
            null,
        ) ?: return null

        val events = ArrayList<CalendarEventSnapshot>()
        cursor.use {
            val titleIdx = it.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
            val beginIdx = it.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
            val endIdx = it.getColumnIndexOrThrow(CalendarContract.Instances.END)
            val allDayIdx = it.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
            val calendarIdIdx = it.getColumnIndexOrThrow(CalendarContract.Events.CALENDAR_ID)
            val descriptionIdx = it.getColumnIndex(CalendarContract.Events.DESCRIPTION)
            val customPackageIdx =
                it.getColumnIndex(CalendarContract.Events.CUSTOM_APP_PACKAGE)
            val customUriIdx = it.getColumnIndex(CalendarContract.Events.CUSTOM_APP_URI)
            while (it.moveToNext()) {
                if (it.getLong(calendarIdIdx) !in visibleCalendarIds) continue
                val event = CalendarEventSnapshot(
                    title = it.getString(titleIdx).orEmpty(),
                    beginMillis = it.getLong(beginIdx),
                    endMillis = it.getLong(endIdx),
                    allDay = it.getInt(allDayIdx) != 0,
                    description = if (descriptionIdx >= 0) it.getString(descriptionIdx) else null,
                    customAppPackage =
                        if (customPackageIdx >= 0) it.getString(customPackageIdx) else null,
                    customAppUri = if (customUriIdx >= 0) it.getString(customUriIdx) else null,
                )
                if (CalendarDayOverride.isAppCreatedEvent(event, context.packageName)) continue
                events.add(event)
            }
        }
        return events
    }
}
