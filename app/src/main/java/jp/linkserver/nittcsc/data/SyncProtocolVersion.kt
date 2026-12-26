package jp.linkserver.nittcsc.data

import org.json.JSONObject

internal const val LEGACY_SYNC_PROTOCOL_VERSION = 0
// 6 -> 7: 同一内容判定・競合検知の正規化強化（配列順・空文字/キー欠落・
// 取り込み時正規化・calendarAutomation 発行元差を同一とみなし、
// syncPayload 側の差分も同一判定に含める）でマージ判定が変わったため。
// 5 -> 6: calendarAutomation / settings / lessonNotificationExclusions データセット追加、
// 同期カテゴリ無効化時のキー省略、メタ欠落時の時刻付け・マージ時メタ時刻の扱い変更のため。
// 4 -> 5: 土曜(6)行の受理と不正行の隔離・既存行保持でマージ判定が変わったため
// （AGENTS.md「競合・マージ判定を変更したら必ず1増やす」）。
// MEGA経路では旧版 syncPayload を破棄してスナップショット同期へ切り替えるため、
// 旧版端末のデータ自体は読み込める。ローカル/Nearby同期は両端末の更新が必要。
internal const val CURRENT_SYNC_PROTOCOL_VERSION = 7
internal const val SYNC_PROTOCOL_VERSION_KEY = "syncProtocolVersion"

internal fun JSONObject.putCurrentSyncProtocolVersion(): JSONObject {
    return put(SYNC_PROTOCOL_VERSION_KEY, CURRENT_SYNC_PROTOCOL_VERSION)
}

internal fun JSONObject.syncProtocolVersionOrLegacy(): Int {
    return optInt(SYNC_PROTOCOL_VERSION_KEY, LEGACY_SYNC_PROTOCOL_VERSION)
        .coerceAtLeast(LEGACY_SYNC_PROTOCOL_VERSION)
}

internal fun requireCurrentSyncProtocol(payload: JSONObject) {
    val incomingVersion = payload.syncProtocolVersionOrLegacy()
    requireCompatibleSyncProtocolVersions(
        localVersion = CURRENT_SYNC_PROTOCOL_VERSION,
        remoteVersion = incomingVersion
    )
}

internal fun requireCompatibleSyncProtocolVersions(localVersion: Int, remoteVersion: Int) {
    require(localVersion == remoteVersion && localVersion == CURRENT_SYNC_PROTOCOL_VERSION) {
        "同期プロトコルのバージョンが異なります。両方の端末でアプリを最新版に更新してください。" +
            " (SKTTP/$remoteVersion / SKTTP/$localVersion)"
    }
}

internal fun requireCompatibleSyncProtocols(local: JSONObject, remote: JSONObject) {
    val localVersion = local.syncProtocolVersionOrLegacy()
    val remoteVersion = remote.syncProtocolVersionOrLegacy()
    requireCompatibleSyncProtocolVersions(localVersion, remoteVersion)
    requireMatchingSecondTermStart(local, remote)
}
