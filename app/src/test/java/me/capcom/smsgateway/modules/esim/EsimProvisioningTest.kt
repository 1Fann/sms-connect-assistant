package me.capcom.smsgateway.modules.esim

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class EsimProvisioningTest {
    @Test fun deleteTargetsExactlyOneRawIdentifier() {
        val iccid = Es10.bytes("981032547698103254FF")
        assertEquals("80E291000FBF330C5A0A981032547698103254FF", Es10.command(Es10.delete(iccid)))
        assertEquals(0, Es10.result(Es10.bytes("BF3303800100"), 0xBF33))
        assertEquals(3, Es10.result(Es10.bytes("BF3303800103"), 0xBF33))
    }

    @Test fun splitsSignedPackageWithoutChangingAnyBytes() {
        val encoded = Es10.bytes("BF3621BF230180A006870101870102A106880103880104A203870105A306860106860107")
        val pieces = EsimProvisioning.packageSegments(encoded)
        assertEquals(listOf("BF3621BF230180", "A006870101", "870102", "A106", "880103", "880104",
            "A203870105", "A306", "860106", "860107"), pieces.map(Es10::hex))
        assertArrayEquals(encoded, pieces.fold(byteArrayOf()) { bytes, piece -> bytes + piece })
        assertEquals("80E21100020102", Es10.command(byteArrayOf(1, 2), false))
        assertEquals("80E29101020304", Es10.command(byteArrayOf(3, 4), true, 1))
        assertThrows(IllegalArgumentException::class.java) { EsimProvisioning.packageSegments(Es10.bytes("BF3600")) }
    }

    @Test fun notificationAcknowledgementStaysBoundToProfileAndOperation() {
        val target = Es10.bytes("981032547698103254FF")
        val other = Es10.bytes("981032547698103255FF")
        fun item(seq: Int, iccid: ByteArray, mask: Int) = Es10.tlv(0xBF2F,
            Es10.tlv(0x80, byteArrayOf(seq.toByte())) +
                Es10.tlv(0x81, byteArrayOf(0, mask.toByte())) + Es10.tlv(0x5A, iccid))
        val listed = Es10.tlv(0xBF28, Es10.tlv(0xA0,
            item(1, target, 0x80) + item(2, other, 0x80) + item(3, target, 0x10)))

        assertEquals(listOf("01"), EsimProvisioning.notificationSequences(listed, target, 0x80).map(Es10::hex))
        assertEquals(listOf("03"), EsimProvisioning.notificationSequences(listed, target, 0x10).map(Es10::hex))
    }

    @Test fun acceptsOnlyStructuredCarrierActivationCodes() {
        val input = ActivationCode.parse("LPA:1\$Smdp.Example.com\$TEST-ORDER\$1.2.3\$1", "1234")
        assertEquals("smdp.example.com", input.host)
        assertEquals("TEST-ORDER", input.matchingId)
        assertEquals("1.2.3", input.oid)
        assertEquals("1234", input.confirmationCode)
        assertNull(ActivationCode.parse("1\$carrier.example.com\$", "").confirmationCode)
        assertThrows(IllegalArgumentException::class.java) { ActivationCode.parse("1\$192.168.0.1\$TOKEN", "") }
        assertThrows(IllegalArgumentException::class.java) { ActivationCode.parse("1\$carrier.example.com/path\$TOKEN", "") }
    }
}
