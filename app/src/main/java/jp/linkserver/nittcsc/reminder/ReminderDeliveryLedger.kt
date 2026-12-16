package jp.linkserver.nittcsc.reminder

import android.content.Context

/**
 * Alarm直接配信＋フォールバックWorkerのように、同じ通知が2経路から
 * 配信されうるリマインダー（追加通知・予定通知）の配信台帳。
 *
 * キーは「予定されていた通知時刻」を先頭に置くこと（辞書順＝時系列順になり、
 * 古いものから捨てられる）。確認→投稿→記録は [withLock] の中で行い、
 * 2経路が同時に走っても片方だけが投稿する。
 */
internal object ReminderDeliveryLedger {
    private val lock = Any()
    private const val KEY_DELIVERED = "delivered_keys"
    private const val MAX_LEDGER = 40

    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    fun wasDelivered(context: Context, preferencesName: String, key: String): Boolean =
        preferences(context, preferencesName)
            .getStringSet(KEY_DELIVERED, emptySet()).orEmpty().contains(key)

    fun markDelivered(context: Context, preferencesName: String, key: String) {
        val prefs = preferences(context, preferencesName)
        val current = prefs.getStringSet(KEY_DELIVERED, emptySet()).orEmpty()
        val next = (current + key).sorted().takeLast(MAX_LEDGER).toSet()
        // 投稿直後にプロセスが落ちても再配信しないよう、非同期applyではなくcommitする。
        prefs.edit().putStringSet(KEY_DELIVERED, next).commit()
    }

    private fun preferences(context: Context, name: String) =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
}
