package me.capcom.smsgateway.modules.esim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Es10Test {
    @Test fun readsEighteenDigitProfileAndPreservesCardIdentifier() {
        val raw = "981032547698103254FF"
        val profile = Es10.readProfiles(Es10.bytes("BF2D17A015E3135A0A${raw}9F700101950102")).single()
        assertEquals("890123456789012345", profile.iccid)
        assertTrue(profile.enabled)
        assertTrue(profile.operational)
        assertEquals("BF3111A00C5A0A${raw}8101FF", Es10.hex(Es10.enable(profile.rawIccid)))
    }
}
