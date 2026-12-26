package jp.linkserver.nittcsc.data

import java.time.LocalDate

/**
 * 同期の誤 dirty 防止のための書き込み差分判定。
 *
 * CloudFileSyncManager は Room の InvalidationTracker で監視テーブルの
 * 書き込みを検知して local dirty 化し dirtyAt を前進させる。SQLite の
 * UPDATE トリガーは値が同じでも発火するため、内容が変わっていない
 * upsert でも「ローカル変更」と誤認され、起動・復帰のたびに dirtyAt が
 * 進んで相手端末の新しい内容に勝ってしまう（同期不安定の原因）。
 *
 * そのため監視テーブルへの書き込みは、ここで「実際に変わる行」だけに
 * 絞ってから行う。updatedAt / createdAt のような時刻だけの差は
 * 内容の変化とはみなさない。
 */

/** [desired] のうち、既存行と内容が異なる（または新規の）行だけを返す。 */
internal fun changedDayTypeRows(
    existingByDate: Map<LocalDate, DayTypeEntity>,
    desired: List<DayTypeEntity>
): List<DayTypeEntity> = desired.filter { existingByDate[it.date] != it }

/**
 * [desired] のうち、キーで引いた既存行と [sameContent] で等しくない行だけを返す。
 * 既存行が無い（新規）行は常に含める。
 */
internal fun <T, K> changedRows(
    existingByKey: Map<K, T>,
    desired: List<T>,
    key: (T) -> K,
    sameContent: (existing: T, desired: T) -> Boolean = { existing, desired -> existing == desired }
): List<T> = desired.filter { row ->
    val existing = existingByKey[key(row)]
    existing == null || !sameContent(existing, row)
}

/** updatedAt だけが違う課題は「内容が同じ」とみなす。 */
internal fun TaskEntity.sameContentAs(other: TaskEntity): Boolean =
    copy(updatedAt = other.updatedAt) == other

/** updatedAt だけが違う予定は「内容が同じ」とみなす。 */
internal fun PlanEntity.sameContentAs(other: PlanEntity): Boolean =
    copy(updatedAt = other.updatedAt) == other

/** updatedAt だけが違う授業メモは「内容が同じ」とみなす。 */
internal fun LessonNoteEntity.sameContentAs(other: LessonNoteEntity): Boolean =
    copy(updatedAt = other.updatedAt) == other

/** createdAt だけが違う授業変更は「内容が同じ」とみなす。 */
internal fun ChangedLessonEntity.sameContentAs(other: ChangedLessonEntity): Boolean =
    copy(createdAt = other.createdAt) == other

/** updatedAt だけが違う試験日程は「内容が同じ」とみなす。 */
internal fun ExamDayScheduleEntity.sameContentAs(other: ExamDayScheduleEntity): Boolean =
    copy(updatedAt = other.updatedAt) == other

/** updatedAt だけが違う試験授業は「内容が同じ」とみなす。 */
internal fun ExamLessonEntity.sameContentAs(other: ExamLessonEntity): Boolean =
    copy(updatedAt = other.updatedAt) == other

/** id / createdAt を除く内容が同じ通知除外かどうか。 */
internal fun LessonNotificationExclusionEntity.sameContentAs(
    other: LessonNotificationExclusionEntity
): Boolean =
    subject == other.subject && teacher == other.teacher && matchTeacher == other.matchTeacher
