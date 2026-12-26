package me.capcom.smsgateway.modules.esim

import android.telephony.ServiceState

/** Only the derived states are returned to the browser, never another subscription's identifier. */
internal data class SlotStatus(
    val presence: String, val iccid: String = "", val service: Int = -1, val roaming: Boolean = false,
    val epoch: String? = null
) {
    fun network(enabled: String?): String {
        if (enabled == null) return "inactive"
        if (presence == "loading") return "registering"
        if (presence == "absent" || presence == "fault" || presence == "locked") return presence
        val actual = iccid.trim().trimEnd('F', 'f')
        if (actual.isBlank()) return "unverified"
        if (enabled != actual) return "mismatch"
        return when (service) {
            ServiceState.STATE_IN_SERVICE -> if (roaming) "roaming" else "registered"
            ServiceState.STATE_EMERGENCY_ONLY -> "emergency"
            ServiceState.STATE_POWER_OFF -> "powerOff"
            ServiceState.STATE_OUT_OF_SERVICE -> "noService"
            else -> "unverified"
        }
    }
}

/** Persist identifiers as digests. A successful read alone is not proof of a previous write. */
internal data class CardChange(
    val card: String, val action: String, val profile: String, val nicknameHash: String = ""
) {
    fun matches(actualCard: String, present: Boolean, enabled: Boolean, nameHash: String?): Boolean =
        card.isNotEmpty() && card == actualCard && profile.isNotEmpty() && when (action) {
            "switch" -> present && enabled
            "download" -> present
            "delete" -> !present
            "metadata" -> present && nicknameHash.isNotEmpty() && nameHash == nicknameHash
            else -> false
        }

    val notification: Int? get() = when (action) {
        "download" -> 0x80
        "delete" -> 0x10
        else -> null
    }
}
