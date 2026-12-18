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

internal fun requireMatchingSecondTermStart(local: JSONObject, remote: JSONObject) {
    // 時間割を同期しない端末ではパーティション解釈に後期開始日は不要。
    // settings データセットを運ぶ MEGA 経路では、勝者設定で後期開始日自体が
    // 更新されるため、事前の一致を要求しない。
    val excluded = local.excludedSyncDatasets() + remote.excludedSyncDatasets()
    if (SchedulerRepository.DATASET_LESSONS in excluded ||
        SchedulerRepository.DATASET_SETTINGS in excluded ||
        local.has(SchedulerRepository.DATASET_SETTINGS) ||
        remote.has(SchedulerRepository.DATASET_SETTINGS)
    ) {
        return
    }
    require(local.optString(SECOND_TERM_START_SYNC_KEY) == remote.optString(SECOND_TERM_START_SYNC_KEY)) {
        "後期開始日の設定が端末間で異なります。両方の端末で同じ日付を設定してください。"
    }
}
