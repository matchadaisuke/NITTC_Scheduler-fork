package jp.linkserver.nittcsc.sync

import jp.linkserver.nittcsc.data.SchedulerRepository
import jp.linkserver.nittcsc.data.SyncRegisteredDeviceEntity
import jp.linkserver.nittcsc.data.requireCompatibleSyncProtocols
import jp.linkserver.nittcsc.data.lessonSyncPartition
import jp.linkserver.nittcsc.data.syncDatasetKeys
import org.json.JSONObject

internal class SyncPayloadCoordinator {
    fun detectConflicts(
        localPayload: JSONObject,
        remotePayload: JSONObject,
        registeredDevice: SyncRegisteredDeviceEntity?,
        forceConflictOnDifference: Boolean
    ): List<SyncConflict> {
        requireCompatibleSyncProtocols(localPayload, remotePayload)
        val localDeviceName = localPayload.getJSONObject("device").optString("deviceName", "この端末")
        val remoteDeviceName = remotePayload.getJSONObject("device").optString("deviceName", "相手端末")
        val conflicts = mutableListOf<SyncConflict>()

        commonDatasets(localPayload, remotePayload).forEach { key ->
            // 文字列比較ではキー順・配列順・空文字/欠落・発行元差だけで
            // 競合扱いになるため、正規形で比較する。
            if (isSameSyncDatasetContent(key, localPayload.opt(key), remotePayload.opt(key))) {
                return@forEach
            }

            val localUpdatedAt = metadataTimestamp(localPayload, key)
            val remoteUpdatedAt = metadataTimestamp(remotePayload, key)
            val bothChanged = hasSyncConflict(
                forceConflictOnDifference = forceConflictOnDifference,
                localUpdatedAt = localUpdatedAt,
                remoteUpdatedAt = remoteUpdatedAt,
                lastSyncedAt = registeredDevice.lastSyncedAt(key)
            )
            if (bothChanged) {
                conflicts += SyncConflict(
                    datasetKey = key,
                    label = datasetLabel(key),
                    localUpdatedAt = localUpdatedAt,
                    remoteUpdatedAt = remoteUpdatedAt,
                    localDeviceName = localDeviceName,
                    remoteDeviceName = remoteDeviceName
                )
            }
        }
        return conflicts
    }

    fun buildMergedPayload(
        localPayload: JSONObject,
        remotePayload: JSONObject,
        remoteDeviceId: String,
        resolutions: Map<String, SyncChoice>
    ): JSONObject {
        requireCompatibleSyncProtocols(localPayload, remotePayload)
        val merged = JSONObject(localPayload.toString())
        val metadata = JSONObject()
        val localMeta = localPayload.getJSONObject("metadata")
        val remoteMeta = remotePayload.getJSONObject("metadata")
        val commonDatasetKeys = commonDatasets(localPayload, remotePayload).toSet()

        commonDatasetKeys.forEach { key ->
            val localUpdatedAt = metadataTimestamp(localPayload, key)
            val remoteUpdatedAt = metadataTimestamp(remotePayload, key)
            val choice = resolveSyncChoice(
                datasetKey = key,
                resolutions = resolutions,
                localUpdatedAt = localUpdatedAt,
                remoteUpdatedAt = remoteUpdatedAt
            )
            val sourcePayload = if (choice == SyncChoice.LOCAL || !remotePayload.has(key)) {
                localPayload
            } else {
                remotePayload
            }
            val sourceMeta = if (sourcePayload === localPayload) localMeta else remoteMeta
            merged.put(key, sourcePayload.get(key))
            metadata.put(
                key,
                JSONObject().also { item ->
                    val sourceUpdatedAt = sourceMeta.optJSONObject(key)?.optLong("updatedAt", 0L) ?: 0L
                    // 勝者の時刻をそのまま保持する。マージ時刻へ膨らませると
                    // 内容不変のデータセットが後の本物の編集に勝ってしまう。
                    item.put("updatedAt", sourceUpdatedAt)
                    item.put(
                        "updatedByDeviceId",
                        sourceMeta.optJSONObject(key)?.optString(
                            "updatedByDeviceId",
                            if (sourcePayload === localPayload) "" else remoteDeviceId
                        ) ?: ""
                    )
                }
            )
        }

        syncDatasetKeys(localPayload, remotePayload)
            .filter { it !in commonDatasetKeys }
            .forEach { key ->
                val source = if (localPayload.has(key)) localPayload else remotePayload
                val sourceMeta = if (source === localPayload) localMeta else remoteMeta
                // 内容が無いキー（カテゴリ無効化等）の metadata は合成しない。
                // 入れると未同期データセットの基準時刻だけが前進してしまう。
                if (source.has(key)) {
                    merged.put(key, source.get(key))
                    metadata.put(key, sourceMeta.optJSONObject(key) ?: JSONObject())
                }
            }

        // settings が勝った場合は後期開始日も勝者設定へ合わせる。
        merged.optJSONObject(SchedulerRepository.DATASET_SETTINGS)?.let { settings ->
            val month = settings.optInt("secondTermStartMonth", 10)
            val day = settings.optInt("secondTermStartDay", 1)
            merged.put("secondTermStart", "$month-$day")
        }
        merged.put("metadata", metadata)
        return merged
    }

    private fun metadataTimestamp(payload: JSONObject, key: String): Long {
        return payload.getJSONObject("metadata").optJSONObject(key)?.optLong("updatedAt", 0L) ?: 0L
    }

    private fun commonDatasets(localPayload: JSONObject, remotePayload: JSONObject): List<String> {
        return syncDatasetKeys(localPayload, remotePayload)
            .filter { key -> localPayload.has(key) && remotePayload.has(key) }
    }

    private fun datasetLabel(key: String): String {
        lessonSyncPartition(key)?.let { partition ->
            return "${partition.academicYear}年度${if (partition.term.name == "FIRST") "前期" else "後期"}の時間割"
        }
        return when (key) {
        SchedulerRepository.DATASET_TASKS -> "課題"
        SchedulerRepository.DATASET_PLANS -> "予定"
        SchedulerRepository.DATASET_LESSONS -> "時間割"
        SchedulerRepository.DATASET_DAY_TYPES -> "A/B表"
        SchedulerRepository.DATASET_LONG_BREAKS -> "長期休み"
        SchedulerRepository.DATASET_CANCELLED_LESSONS -> "休講情報"
        SchedulerRepository.DATASET_CHANGED_LESSONS -> "授業変更"
        SchedulerRepository.DATASET_LESSON_NOTES -> "授業メモ"
        SchedulerRepository.DATASET_EXAM_TIMETABLES -> "テスト時間割"
        SchedulerRepository.DATASET_CALENDAR_AUTOMATION -> "カレンダー判定"
        SchedulerRepository.DATASET_SETTINGS -> "設定"
        SchedulerRepository.DATASET_NOTIFICATION_EXCLUSIONS -> "通知除外"
        else -> key
        }
    }

    private fun SyncRegisteredDeviceEntity?.lastSyncedAt(key: String): Long {
        val device = this ?: return 0L
        return when (key) {
            SchedulerRepository.DATASET_TASKS -> device.lastTasksSyncAt
            SchedulerRepository.DATASET_PLANS -> device.lastPlansSyncAt
        SchedulerRepository.DATASET_LESSONS -> device.lastLessonsSyncAt
            SchedulerRepository.DATASET_DAY_TYPES -> device.lastDayTypesSyncAt
            SchedulerRepository.DATASET_LONG_BREAKS -> device.lastLongBreaksSyncAt
            SchedulerRepository.DATASET_CANCELLED_LESSONS -> device.lastCancelledLessonsSyncAt
            SchedulerRepository.DATASET_CHANGED_LESSONS -> device.lastChangedLessonsSyncAt
            SchedulerRepository.DATASET_LESSON_NOTES -> device.lastLessonNotesSyncAt
            SchedulerRepository.DATASET_EXAM_TIMETABLES -> device.lastExamTimetablesSyncAt
        // calendarAutomation / settings / lessonNotificationExclusions と
        // lessons パーティションの基準時刻は、既存の JSON マップ列に同居させる
        // （Room スキーマ変更なしで競合判定の基準を持たせるため）。
        else -> runCatching {
            JSONObject(device.lastLessonPartitionsSyncAt).optLong(key, 0L)
        }.getOrDefault(0L)
        }
    }
}

internal fun hasSyncConflict(
    forceConflictOnDifference: Boolean,
    localUpdatedAt: Long,
    remoteUpdatedAt: Long,
    lastSyncedAt: Long
): Boolean {
    return forceConflictOnDifference ||
        (localUpdatedAt > lastSyncedAt && remoteUpdatedAt > lastSyncedAt)
}

internal fun resolveSyncChoice(
    datasetKey: String,
    resolutions: Map<String, SyncChoice>,
    localUpdatedAt: Long,
    remoteUpdatedAt: Long
): SyncChoice {
    return resolutions[datasetKey]
        ?: if (datasetKey == SchedulerRepository.DATASET_CANCELLED_LESSONS) {
            resolutions[SchedulerRepository.DATASET_LESSONS]
        } else {
            null
        }
        ?: if (remoteUpdatedAt > localUpdatedAt) SyncChoice.REMOTE else SyncChoice.LOCAL
}
