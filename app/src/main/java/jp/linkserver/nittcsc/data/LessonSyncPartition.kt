package jp.linkserver.nittcsc.data

import jp.linkserver.nittcsc.logic.TimetableTerm
import org.json.JSONObject

internal data class LessonSyncPartition(val academicYear: Int, val term: TimetableTerm) {
    val datasetKey: String get() = "lessons/$academicYear/${term.name}"
}

internal fun lessonSyncPartition(key: String): LessonSyncPartition? {
    val parts = key.split('/')
    if (parts.size != 3 || parts[0] != SchedulerRepository.DATASET_LESSONS) return null
    val year = parts[1].toIntOrNull()?.takeIf { it in 1900..9999 } ?: return null
    val term = TimetableTerm.entries.firstOrNull { it.name == parts[2] } ?: return null
    return LessonSyncPartition(year, term)
}

internal fun JSONObject.lessonPartitionKeys(): Set<String> = keys().asSequence()
    .filter { lessonSyncPartition(it) != null }
    .toSet()

internal fun syncDatasetKeys(local: JSONObject, remote: JSONObject? = null): List<String> =
    SchedulerRepository.SYNC_DATASET_KEYS.filter { it != SchedulerRepository.DATASET_LESSONS } +
        (local.lessonPartitionKeys() + remote?.lessonPartitionKeys().orEmpty()).sorted()

internal const val SECOND_TERM_START_SYNC_KEY = "secondTermStart"

internal fun JSONObject.excludedSyncDatasets(): Set<String> {
    val arr = optJSONArray("excludedDatasets") ?: return emptySet()
    return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        .toSet()
}

/**
 * 後期開始日の不一致を免除するか。マージ前の検証（[requireMatchingSecondTermStart]）と
 * 適用側（applySyncPayload）で必ず同じ条件を使うこと。条件がずれると、マージは
 * 通るのに適用で検証失敗し、全データセットがロールバックして同期状態も進まない
 * 恒常失敗になる。
 *
 * - 時間割（lessons）を同期しない場合はパーティション解釈に後期開始日は不要。
 * - 設定（settings）を同期しない場合は、後期開始日が端末ごとに違っても
 *   時間割パーティション自体は年度・学期キーで解釈できるため免除する。
 * - settings データセットを運び実際に適用する経路では、勝者設定で
 *   後期開始日自体が更新されるため事前の一致を要求しない。
 */
internal fun isSecondTermStartMismatchExempt(
    excludedDatasets: Set<String>,
    settingsCarried: Boolean
): Boolean =
    SchedulerRepository.DATASET_LESSONS in excludedDatasets ||
        SchedulerRepository.DATASET_SETTINGS in excludedDatasets ||
        settingsCarried

internal fun requireMatchingSecondTermStart(local: JSONObject, remote: JSONObject) {
    val excluded = local.excludedSyncDatasets() + remote.excludedSyncDatasets()
    if (isSecondTermStartMismatchExempt(
            excludedDatasets = excluded,
            settingsCarried = local.has(SchedulerRepository.DATASET_SETTINGS) ||
                remote.has(SchedulerRepository.DATASET_SETTINGS)
        )
    ) {
        return
    }
    require(local.optString(SECOND_TERM_START_SYNC_KEY) == remote.optString(SECOND_TERM_START_SYNC_KEY)) {
        "後期開始日の設定が端末間で異なります。両方の端末で同じ日付を設定してください。"
    }
}
