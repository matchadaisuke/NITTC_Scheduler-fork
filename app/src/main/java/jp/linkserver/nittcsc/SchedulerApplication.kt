package jp.linkserver.nittcsc

import android.app.Application
import android.util.Log
import jp.linkserver.nittcsc.calendar.CalendarDayOverrideCoordinator
import jp.linkserver.nittcsc.data.CalendarAutomationSyncStore
import jp.linkserver.nittcsc.reminder.NotificationScheduleCoordinator
import jp.linkserver.nittcsc.sync.CloudFileSyncManager
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class SchedulerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // 他の初期化より先に入れ、初期化中のクラッシュも記録できるようにする。
        CrashLog.install(this)
        // カレンダー判定結果の発行・受信スロットを読み込む（他端末判定の適用用）。
        CalendarAutomationSyncStore.load(this)
        // Issue #4: 設定・信号キャッシュを読み込み、定期確認を用意する。
        CalendarDayOverrideCoordinator.start(this)
        NotificationScheduleCoordinator.start(this)
        // アラーム/Worker起動のプロセスでもDB変更監視と定期同期を有効にする（即時同期はしない）。
        CloudFileSyncManager.ensureBackgroundSync(this)
    }
}

/**
 * 未捕捉例外をアプリ内部ストレージへ永続記録するグローバルハンドラ。
 *
 * 記録後は既存（システム既定）のハンドラへ必ず委譲し、クラッシュ時の
 * 挙動（プロセス終了・システムのクラッシュ表示）は変えない。
 * 記録自体の失敗で元のクラッシュ処理を妨げないよう、記録は全て
 * runCatchingで包む。件数上限を超えた古い記録は切り捨てる。
 */
internal object CrashLog {

    private const val TAG = "CrashLog"
    private const val LOG_FILE_NAME = "crash_log.txt"
    private const val MAX_ENTRIES = 20
    private const val MAX_ENTRY_CHARS = 8_000
    private const val ENTRY_SEPARATOR = "\n----- crash -----\n"

    @Volatile
    private var installed = false

    fun install(application: Application) {
        if (installed) return
        installed = true
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        val logFile = File(application.filesDir, LOG_FILE_NAME)
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { appendEntry(logFile, formatEntry(thread, throwable)) }
                .onFailure { Log.e(TAG, "Failed to persist crash log", it) }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                // 既定ハンドラが無い環境では、記録だけして生き残らないよう終了させる。
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    private fun formatEntry(thread: Thread, throwable: Throwable): String {
        val timestamp = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .format(Instant.now().atZone(ZoneId.systemDefault()))
        val stackTrace = Log.getStackTraceString(throwable)
        return buildString {
            append("time=").append(timestamp).append('\n')
            append("thread=").append(thread.name).append('\n')
            append(stackTrace)
        }.take(MAX_ENTRY_CHARS)
    }

    @Synchronized
    private fun appendEntry(logFile: File, entry: String) {
        val existing = if (logFile.exists()) logFile.readText() else ""
        val trimmed = trimCrashLogEntries(existing, entry, MAX_ENTRIES, ENTRY_SEPARATOR)
        // 書き込み途中のクラッシュで全件失わないよう、一時ファイル経由で置き換える。
        val tempFile = File(logFile.parentFile, "$LOG_FILE_NAME.tmp")
        tempFile.writeText(trimmed)
        if (!tempFile.renameTo(logFile)) {
            logFile.writeText(trimmed)
            tempFile.delete()
        }
    }
}

/**
 * 既存ログへ新しい記録を追記し、直近[maxEntries]件だけを残した文字列を返す。
 * Android APIに依存しない純粋関数（ユニットテスト対象）。
 */
internal fun trimCrashLogEntries(
    existing: String,
    newEntry: String,
    maxEntries: Int,
    separator: String
): String {
    val entries = existing.split(separator).filter { it.isNotBlank() } + newEntry
    return entries.takeLast(maxEntries.coerceAtLeast(1)).joinToString(separator)
}
