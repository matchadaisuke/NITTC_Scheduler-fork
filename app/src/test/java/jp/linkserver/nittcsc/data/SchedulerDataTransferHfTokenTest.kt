package jp.linkserver.nittcsc.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/**
 * hfToken は秘密情報のため、エクスポート（MEGA同期ペイロード兼用）に含めず、
 * インポートでも JSON 内の値を取り込まず端末側の既存トークンを保持する回帰テスト。
 */
class SchedulerDataTransferHfTokenTest {
    private val termStart: LocalDate = LocalDate.of(2026, 4, 1)
    private val termEnd: LocalDate = LocalDate.of(2027, 3, 31)

    @Test
    fun exportedSettingsJsonDoesNotContainHfToken() {
        val settings = SettingsEntity(
            termStart = termStart,
            termEnd = termEnd,
            hfToken = "hf_secret_token_value"
        )
        val json = exportedSettingsJson(settings)
        assertFalse(json.has("hfToken"))
        assertFalse(json.toString().contains("hf_secret_token_value"))
    }

    @Test
    fun importedSettingsIgnoreJsonHfTokenAndKeepExistingToken() {
        // 旧版バックアップ等、JSON内にトークンが入っていても取り込まない。
        val json = JSONObject()
            .put("termStart", termStart.toString())
            .put("termEnd", termEnd.toString())
            .put("hfToken", "hf_imported_secret")
        val imported = importedSettingsEntity(json, importVersion = 20, existingHfToken = "hf_device_token")
        assertEquals("hf_device_token", imported.hfToken)
    }

    @Test
    fun importedSettingsWithoutExistingTokenStayNull() {
        // 新端末への復元ではトークンは引き継がれず、再入力が必要になる。
        val json = JSONObject()
            .put("termStart", termStart.toString())
            .put("termEnd", termEnd.toString())
            .put("hfToken", "hf_imported_secret")
        val imported = importedSettingsEntity(json, importVersion = 20, existingHfToken = null)
        assertNull(imported.hfToken)
    }

    @Test
    fun exportImportRoundTripKeepsDeviceToken() {
        val exported = exportedSettingsJson(
            SettingsEntity(termStart = termStart, termEnd = termEnd, hfToken = "hf_device_token")
        )
        val imported = importedSettingsEntity(exported, importVersion = 20, existingHfToken = "hf_device_token")
        assertEquals("hf_device_token", imported.hfToken)
        assertEquals(termStart, imported.termStart)
        assertEquals(termEnd, imported.termEnd)
    }
}
