package me.capcom.smsgateway.modules.esim

import android.content.SharedPreferences

/** Single writer (EsimManager). Never store activation data, EIDs, ICCIDs or SMS content. */
internal class EsimJournal(private val prefs: SharedPreferences) {
    fun start(slot: Int, change: CardChange) {
        check(prefs.edit().putBoolean("inflight", true).putInt("inflight-slot", slot)
            .putString("change-card", change.card).putString("change-action", change.action)
            .putString("change-profile", change.profile).putString("change-name", change.nicknameHash)
            .commit()) { "无法保存操作状态，未写卡" }
    }

    fun pending() = CardChange(prefs.getString("change-card", null).orEmpty(),
        prefs.getString("change-action", null).orEmpty(), prefs.getString("change-profile", null).orEmpty(),
        prefs.getString("change-name", null).orEmpty())

    fun finish(confirmed: CardChange? = null) {
        // Commit the receipt and remove the inflight marker together.
        val edit = prefs.edit().putBoolean("inflight", false).remove("inflight-slot")
            .remove("change-card").remove("change-action").remove("change-profile").remove("change-name")
        if (confirmed?.notification != null) {
            val key = receiptKey(confirmed)
            val keys = prefs.getStringSet("receipts", emptySet()).orEmpty() + key
            edit.putStringSet("receipts", keys)
        }
        check(edit.commit()) { "操作记录保存失败，请重新读卡确认" }
    }

    private fun receiptKey(change: CardChange) = "${change.card}:${change.action}:${change.profile}"

    fun receipts(card: String): List<CardChange> =
        prefs.getStringSet("receipts", emptySet()).orEmpty().mapNotNull { key ->
            val parts = key.split(':')
            if (parts.size != 3 || parts[0] != card) null
            else CardChange(card, parts[1], parts[2]).takeIf { it.notification != null }
        }

    fun deliver(change: CardChange, send: ((String) -> Boolean, (String) -> Unit) -> Boolean): Boolean {
        val key = receiptKey(change)
        val delivered = "delivered-$key"
        val ok = send({ fingerprint -> prefs.getString(delivered, null) == fingerprint },
            { fingerprint -> check(prefs.edit().putString(delivered, fingerprint).commit()) })
        if (!ok) return false
        val remaining = prefs.getStringSet("receipts", emptySet()).orEmpty() - key
        return prefs.edit().putStringSet("receipts", remaining).remove(delivered).commit()
    }
}
