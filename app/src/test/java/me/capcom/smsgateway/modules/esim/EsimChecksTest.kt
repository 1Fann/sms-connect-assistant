package me.capcom.smsgateway.modules.esim

import android.content.SharedPreferences
import android.telephony.ServiceState
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class EsimChecksTest {
    @Test fun networkMustBelongToTheEnabledProfile() {
        val live = SlotStatus("present", "123FF", ServiceState.STATE_IN_SERVICE)
        assertEquals("registered", live.network("123"))
        assertEquals("roaming", live.copy(roaming = true).network("123"))
        assertEquals("mismatch", live.network("124"))
        assertEquals("unverified", live.copy(iccid = "").network("123"))
        assertEquals("inactive", live.network(null))
        assertEquals("registering", live.copy(presence = "loading").network("123"))
        assertEquals("absent", live.copy(presence = "absent").network("123"))
        assertEquals("powerOff", live.copy(service = ServiceState.STATE_POWER_OFF).network("123"))
        assertEquals("noService", live.copy(service = ServiceState.STATE_OUT_OF_SERVICE).network("123"))
        assertEquals("emergency", live.copy(service = ServiceState.STATE_EMERGENCY_ONLY).network("123"))
    }

    @Test fun interruptedWriteMustMatchOriginalCardAndExpectedOutcome() {
        val change = CardChange("original", "switch", "target")
        assertFalse(change.matches("other", true, true, null))
        assertFalse(change.matches("original", true, false, null))
        assertTrue(change.matches("original", true, true, null))
        val deletion = change.copy(action = "delete")
        assertFalse(deletion.matches("other", false, false, null))
        assertFalse(deletion.matches("original", true, false, null))
        assertTrue(deletion.matches("original", false, false, null))
        assertFalse(change.copy(action = "download").matches("original", false, false, null))
        val edit = change.copy(action = "metadata", nicknameHash = "new")
        assertFalse(edit.matches("original", true, true, "old"))
        assertTrue(edit.matches("original", true, false, "new"))
        assertFalse(CardChange("", "", "").matches("original", true, true, null))
    }

    @Test fun receiptSurvivesRestartAndAcknowledgementFailure() {
        val prefs = inMemoryPreferences()
        val change = CardChange("card", "download", "profile")
        val first = EsimJournal(prefs)
        first.start(2, change)
        assertEquals(change, EsimJournal(prefs).pending())
        first.finish(change)
        assertTrue(first.receipts("other").isEmpty())
        assertEquals(listOf(change), EsimJournal(prefs).receipts("card"))
        var posts = 0
        fun attempt(ack: Boolean) = EsimJournal(prefs).deliver(change) { delivered, remember ->
            if (!delivered("payload")) { posts++; remember("payload") }
            ack
        }
        assertFalse(attempt(false))
        assertEquals(listOf(change), EsimJournal(prefs).receipts("card"))
        assertTrue(attempt(true))
        assertEquals(1, posts)
        assertTrue(EsimJournal(prefs).receipts("card").isEmpty())
    }

    private fun inMemoryPreferences(): SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        val loader = javaClass.classLoader
        val editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { self, method, args ->
            when (method.name) {
                "commit" -> true
                "remove" -> { data.remove(args[0] as String); self }
                else -> { data[args[0] as String] = args[1]; self }
            }
        }
        return Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            if (method.name == "edit") editor else data[args[0] as String] ?: args[1]
        } as SharedPreferences
    }
}
