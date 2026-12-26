package me.capcom.smsgateway.modules.esim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EsimNicknameTest {
    @Test fun renameKeepsOriginalTagsAndSupportsResetToCarrierName() {
        val raw = "Original\nt:旅行\u0011用 d:270812:续费"
        val updated = EsimNickname.rename(raw, "新名称")
        assertEquals("新名称\nt:旅行\u0011用 d:270812:续费", updated)
        assertEquals("t:旅行\u0011用 d:270812:续费", EsimNickname.rename(raw, ""))
        assertEquals(raw, EsimNickname.rename(raw, "Original"))
    }

    @Test fun tagEditsRoundTripWithNekokoEscapes() {
        val tags = EsimNickname.retag("旅行卡\nt:旧 d:260101", listOf("数据: 主卡"),
            listOf(EsimNickname.DateTag("2027-08-12", "先续费: 提醒")))
        assertEquals("旅行卡\nt:数据\u0003\u0011主卡 d:270812:先续费\u0003\u0011提醒", tags)
        assertEquals("旅行卡", EsimNickname.retag(tags, emptyList(), emptyList()))
        assertEquals(listOf("数据: 主卡"), EsimNickname.parse(tags).labels)
        assertEquals(listOf(EsimNickname.DateTag("2027-08-12", "先续费: 提醒")), EsimNickname.parse(tags).dates)
        assertTrue(runCatching { EsimNickname.rename("", "字".repeat(65)) }.isFailure)
    }

    @Test fun encodesUtf8SetNicknameForTheSelectedProfile() {
        val iccid = Es10.bytes("981032547698103254FF")
        val command = Es10.setNickname(iccid, "卡")
        assertEquals("BF29115A0A981032547698103254FF9003E58DA1", Es10.hex(command))
        assertEquals(0, Es10.result(Es10.bytes("BF2903800100"), 0xBF29))
    }

    @Test fun decodesOnCardLabelsAndDateNotesBeforeStrippingControlBytes() {
        val title = "旅行套餐\nt:备用\u0011号码 t:用途\u0003数据 d:270131:自动\u0011续费"
        val data = Es10.tlv(0xBF2D, Es10.tlv(0xA0, Es10.tlv(0xE3,
            Es10.bytes("5A0A981032547698103254FF9F700101950102") +
                Es10.tlv(0x90, title.toByteArray(Charsets.UTF_8)))))
        val profile = Es10.readProfiles(data).single()
        assertEquals("旅行套餐", profile.name)
        assertEquals(listOf("备用 号码", "用途:数据"), profile.labels)
        assertEquals(listOf(EsimNickname.DateTag("2027-01-31", "自动 续费")), profile.dates)
    }

    @Test fun handlesLegacyTagsAndDoesNotInventAnExpiryForInvalidDates() {
        val result = EsimNickname.parse("t:旅行 Japan d:20281231 D:270229 t:旅行")
        assertEquals("Japan", result.name)
        assertEquals(listOf("旅行", "日期 270229"), result.labels)
        assertEquals(listOf(EsimNickname.DateTag("2028-12-31", null)), result.dates)
        assertTrue(EsimNickname.parse("budget:plan").labels.isEmpty())
        assertEquals("budget:plan", EsimNickname.parse("budget:plan").name)
    }

    @Test fun tagOnlyNicknameKeepsCardLabelAndFallsBackToProfileName() {
        val data = Es10.tlv(0xBF2D, Es10.tlv(0xA0, Es10.tlv(0xE3,
            Es10.bytes("5A0A981032547698103254FF9F700100950102") +
                Es10.tlv(0x90, "t:流量".toByteArray(Charsets.UTF_8)) +
                Es10.tlv(0x92, "运营商套餐".toByteArray(Charsets.UTF_8)))))
        val profile = Es10.readProfiles(data).single()
        assertEquals("运营商套餐", profile.name)
        assertEquals(listOf("流量"), profile.labels)
    }
}

