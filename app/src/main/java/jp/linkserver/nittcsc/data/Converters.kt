package jp.linkserver.nittcsc.data

import androidx.room.TypeConverter
import jp.linkserver.nittcsc.logic.PeriodLabelStyle
import jp.linkserver.nittcsc.logic.TimetableTerm
import java.time.LocalDate

/**
 * Room用TypeConverter。
 *
 * 未知値ポリシー（全Converter共通）:
 * 保存済み文字列が未知・破損していても例外を投げず、安全側の既定値へ寄せる。
 * 将来バージョンが追加したenum値を旧バージョンで読んだ場合や、DB破損・
 * 手作業編集で不正値が入った場合でも、読み取り全体がクラッシュして
 * アプリが起動不能になる事態を避けるため。
 * - 非null enum: その型の既定値（通常の初期値）を返す。
 * - nullable enum: 値を捏造せずnullを返す。
 * - LocalDate: null入力はnull。不正文字列は今日を返す
 *   （nullを返すと非null列の読み取りで結局クラッシュし、epoch等の
 *   極端な日付は期間再構築などの範囲処理を暴走させるため）。
 * 既定値へ寄せた行は、次回その行が書き戻されれば既定値で上書きされる。
 */
class Converters {
    @TypeConverter
    fun fromLocalDate(value: LocalDate?): String? = value?.toString()

    @TypeConverter
    fun toLocalDate(value: String?): LocalDate? =
        value?.let { runCatching { LocalDate.parse(it.trim()) }.getOrDefault(LocalDate.now()) }

    @TypeConverter
    fun fromDayType(value: DayType): String = value.name

    @TypeConverter
    fun toDayType(value: String): DayType = enumOrDefault(value, DayType.A)

    @TypeConverter
    fun fromNullableDayType(value: DayType?): String? = value?.name

    @TypeConverter
    fun toNullableDayType(value: String?): DayType? =
        value?.let { runCatching { DayType.valueOf(it.trim()) }.getOrNull() }

    @TypeConverter
    fun fromLessonMode(value: LessonMode): String = value.name

    @TypeConverter
    fun toLessonMode(value: String): LessonMode = enumOrDefault(value, LessonMode.WEEKLY)

    @TypeConverter
    fun fromTimetableTerm(value: TimetableTerm): String = value.name

    @TypeConverter
    fun toTimetableTerm(value: String): TimetableTerm = enumOrDefault(value, TimetableTerm.FIRST)

    @TypeConverter
    fun fromLessonStartNotificationChipMode(value: LessonStartNotificationChipMode): String = value.name

    @TypeConverter
    fun toLessonStartNotificationChipMode(value: String): LessonStartNotificationChipMode =
        enumOrDefault(value, LessonStartNotificationChipMode.MINUTE_TEXT)

    @TypeConverter
    fun fromPeriodLabelStyle(value: PeriodLabelStyle): String = value.name

    @TypeConverter
    fun toPeriodLabelStyle(value: String): PeriodLabelStyle =
        enumOrDefault(value, PeriodLabelStyle.PAIR_KOSHI)

    private inline fun <reified T : Enum<T>> enumOrDefault(value: String, default: T): T =
        runCatching { enumValueOf<T>(value.trim()) }.getOrDefault(default)
}
