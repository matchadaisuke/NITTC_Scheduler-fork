package jp.linkserver.nittcsc.calendar

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import jp.linkserver.nittcsc.logic.CalendarDayEvent
import jp.linkserver.nittcsc.logic.CalendarDayOverride
import jp.linkserver.nittcsc.logic.CalendarEventSnapshot
import java.time.LocalDate
import java.time.ZoneId

/**
 * 端末カレンダー（Googleカレンダー等の同期済みカレンダーを含む）から
 * 指定日の予定を読むリーダー。Issue #8 用。
 *
 * 除外条件は Issue #4（[DeviceCalendarDayOverrideReader]）に揃える:
 * - 表示中（VISIBLE=1）のカレンダーのみ
 * - 削除済み（deleted = 0）予定は除外
 * - アプリ自身が書き込んだ授業・課題・予定イベントは
 *   [CalendarDayOverride.isAppCreatedEvent] で常時除外
 *   （CUSTOM_APP_PACKAGE / CUSTOM_APP_URI / 説明文マーカーの全判定。
 *   自分の出力で時程が自己強化されるのを防ぐ）
 */
object CalendarDayEventReader {
    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    /** 権限なし・プロバイダ異常時は null（＝判定不能。呼び出し側は変更しない）。 */
    fun eventsOn(context: Context, date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): List<CalendarDayEvent>? {
        if (!hasPermission(context)) return null
        val visibleCalendarIds = visibleCalendarIds(context) ?: return null
        if (visibleCalendarIds.isEmpty()) return emptyList()
        val begin = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(begin.toString()).appendPath(end.toString()).build()

        // Instances で任意列を投影できないプロバイダ向けに、列を落として
        // 段階的に再試行する。列が取れない場合も説明文マーカー判定は残る。
        val base = listOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Events.CALENDAR_ID
        )
        val attempts = listOf(
            base + CalendarContract.Events.CUSTOM_APP_PACKAGE +
                CalendarContract.Events.CUSTOM_APP_URI,
            base + CalendarContract.Events.CUSTOM_APP_PACKAGE,
            base
        )
        for (projection in attempts) {
            val result = runCatching {
                query(context, uri, projection, visibleCalendarIds)
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    /** 表示中のカレンダーID集合。取得失敗時は null（＝読めていない）。 */
    private fun visibleCalendarIds(context: Context): Set<Long>? =
        runCatching {
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID),
                "${CalendarContract.Calendars.VISIBLE} = 1",
                null,
                null
            )?.use { cursor ->
                buildSet {
                    while (cursor.moveToNext()) add(cursor.getLong(0))
                }
            }
        }.getOrNull()

    private fun query(
        context: Context,
        uri: Uri,
        projection: List<String>,
        visibleCalendarIds: Set<Long>
    ): List<CalendarDayEvent>? =
        context.contentResolver.query(
            uri,
            projection.toTypedArray(),
            // 削除済み（同期で消えた）予定を判定材料にしない（#4 と同じ）。
            "deleted = 0",
            null,
            null
        )?.use { cursor ->
            val titleIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
            val descriptionIdx = cursor.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
            val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
            val calendarIdIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.CALENDAR_ID)
            val customPackageIdx =
                cursor.getColumnIndex(CalendarContract.Events.CUSTOM_APP_PACKAGE)
            val customUriIdx = cursor.getColumnIndex(CalendarContract.Events.CUSTOM_APP_URI)
            buildList {
                while (cursor.moveToNext()) {
                    if (cursor.getLong(calendarIdIdx) !in visibleCalendarIds) continue
                    val title = cursor.getString(titleIdx).orEmpty()
                    val description =
                        if (descriptionIdx >= 0) cursor.getString(descriptionIdx).orEmpty() else ""
                    // アプリ由来イベントは CUSTOM_APP_PACKAGE の有無によらず
                    // URI・説明文マーカーも含めて常時除外する（#4 と同じ判定）。
                    val snapshot = CalendarEventSnapshot(
                        title = title,
                        beginMillis = 0L,
                        endMillis = 0L,
                        allDay = allDayIdx >= 0 && cursor.getInt(allDayIdx) != 0,
                        description = description,
                        customAppPackage =
                            if (customPackageIdx >= 0) cursor.getString(customPackageIdx) else null,
                        customAppUri =
                            if (customUriIdx >= 0) cursor.getString(customUriIdx) else null
                    )
                    if (CalendarDayOverride.isAppCreatedEvent(snapshot, context.packageName)) {
                        continue
                    }
                    if (title.isBlank() && description.isBlank()) continue
                    add(CalendarDayEvent(title, description, snapshot.allDay))
                }
            }
        }
}
