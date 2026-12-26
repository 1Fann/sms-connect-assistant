package me.capcom.smsgateway.modules.esim

import android.util.Base64
import com.google.gson.JsonObject
import me.capcom.smsgateway.modules.iphone.PrivateStore
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** GSMA SGP.22 ES9+/ES10b orchestration. Signed structures go to the eUICC unchanged. */
internal class EsimProvisioning(private val reader: EsimReader, private val server: SmdpClient) {
    fun install(
        slot: Int, channel: String, code: ActivationCode, update: (String) -> Unit,
        authorize: () -> Unit, beforeWrite: (rawIccid: ByteArray) -> Unit
    ): ByteArray {
        val challenge = Es10.root(reader.read(channel, Es10.bytes("BF2E00")), 0xBF2E)
            .single { it.tag == 0x80 }.value.also { require(it.size == 16) }
        val info = reader.read(channel, Es10.bytes("BF2000"))
        Es10.root(info, 0xBF20)
        update("正在与运营商建立会话")
        val initial = server.post(code.host, "initiateAuthentication", mapOf(
            "smdpAddress" to code.host, "euiccChallenge" to b64(challenge), "euiccInfo1" to b64(info)
        ))
        val tx = initial.get("transactionId").asString
        require(tx.matches(Regex("(?:[a-fA-F0-9]{2}){1,16}")))
        val txBytes = Es10.bytes(tx)
        var installed = false
        var cancellation = 16
        try {
            val certificate = initial.der("serverCertificate", 0x30)
            code.oid?.let { expected ->
                val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
                check(cert.subjectAlternativeNames.orEmpty().any { it.getOrNull(0) == 8 && it.getOrNull(1) == expected }) {
                    "运营商证书与激活码的服务器标识不一致"
                }
            }
            authorize()
            val device = Es10.tlv(0xA1, Es10.tlv(0x80, reader.tac(slot)) + Es10.bytes("A100"))
            val session = Es10.tlv(0xA0, Es10.tlv(0x80, code.matchingId.toByteArray(Charsets.US_ASCII)) + device)
            val auth = reader.storeData(channel, Es10.tlv(0xBF38,
                initial.der("serverSigned1", 0x30) + initial.der("serverSignature1", 0x5F37) +
                    initial.der("euiccCiPKIdToBeUsed", 0x04) + certificate + session), authorize)
            check(Es10.root(auth, 0xBF38).single().tag == 0xA0) { "eSIM 卡未通过运营商身份验证" }
            val metadataResponse = server.post(code.host, "authenticateClient", mapOf(
                "transactionId" to tx, "authenticateServerResponse" to b64(auth)
            ))
            val metadata = Es10.root(metadataResponse.der("profileMetadata", 0xBF25), 0xBF25)
            val rawIccid = metadata.single { it.tag == 0x5A }.value
            require(rawIccid.size == 10 && Es10.decodeIccid(rawIccid).matches(Regex("[0-9]{18,20}")))
            if (metadata.singleOrNull { it.tag == 0x99 }?.value?.drop(1)?.any { it.toInt() != 0 } == true) {
                cancellation = 3
                error("运营商配置含有额外使用限制，请到安卓 9eSIM 应用查阅并确认")
            }
            val signed = metadataResponse.der("smdpSigned2", 0x30)
            val signedFields = Es10.root(signed, 0x30)
            require(signedFields.single { it.tag == 0x80 }.value.contentEquals(txBytes))
            val codeRequired = signedFields.single { it.tag == 0x01 }.value.single().toInt() != 0
            check(!codeRequired || code.confirmationCode != null) { "此套餐需要运营商提供的确认码" }
            val confirmation = if (codeRequired) {
                val sha = MessageDigest.getInstance("SHA-256")
                Es10.tlv(0x04, sha.digest(sha.digest(requireNotNull(code.confirmationCode).toByteArray(Charsets.UTF_8)) + txBytes))
            } else byteArrayOf()
            authorize()
            update("正在获取运营商配置包")
            val prepared = reader.storeData(channel, Es10.tlv(0xBF21,
                signed + metadataResponse.der("smdpSignature2", 0x5F37) + confirmation +
                    metadataResponse.der("smdpCertificate", 0x30)), authorize)
            check(Es10.root(prepared, 0xBF21).single().tag == 0xA0) { "eSIM 卡未能准备下载，请核对确认码" }
            val result = server.post(code.host, "getBoundProfilePackage", mapOf(
                "transactionId" to tx, "prepareDownloadResponse" to b64(prepared)
            ))
            val segments = packageSegments(result.der("boundProfilePackage", 0xBF36))
            authorize()
            beforeWrite(rawIccid)
            cancellation = 5
            var reply = byteArrayOf()
            for ((index, segment) in segments.withIndex()) {
                if (index == 0 || index % 12 == 0) update("正在写入 eSIM 配置（${index * 100 / segments.size}%）")
                reply = reader.storeData(channel, segment, authorize)
            }
            if (reply.isNotEmpty()) {
                val data = Es10.root(reply, 0xBF37).single { it.tag == 0xBF27 }.children()
                check(data.single { it.tag == 0xA2 }.children().single().tag == 0xA0) { "eSIM 卡报告安装失败" }
            }
            installed = true
            return rawIccid
        } finally {
            if (!installed) runCatching {
                val response = reader.storeData(channel, Es10.tlv(0xBF41,
                    Es10.tlv(0x80, txBytes) + Es10.tlv(0x81, byteArrayOf(cancellation.toByte()))))
                if (Es10.root(response, 0xBF41).single().tag == 0xA0) {
                    server.post(code.host, "cancelSession", mapOf(
                        "transactionId" to tx, "cancelSessionResponse" to b64(response)
                    ), allowEmpty = true)
                }
            }
        }
    }

    private data class PendingNotification(val sequence: ByteArray, val host: String, val payload: ByteArray)

    /** Release the card before talking to the operator. Reopen only to acknowledge delivery. */
    fun notify(
        slot: Int, eid: String, profile: String, operation: Int, authorized: () -> Boolean,
        delivered: (String) -> Boolean, recordDelivery: (String) -> Unit
    ): Boolean = runCatching {
        fun matches(raw: ByteArray) = raw.size == 10 && PrivateStore.hash(eid + ":" + Es10.decodeIccid(raw)) == profile
        fun checkCard(channel: String) {
            check(authorized() && Es10.readEid(reader.read(channel, Es10.eid)) == eid)
        }
        fun sequences(channel: String) = notificationSequences(
            reader.read(channel, Es10.bytes("BF2800")), operation, ::matches
        )
        val pending = reader.session(slot, provisioning = true) { channel ->
            checkCard(channel)
            val candidates = sequences(channel)
            if (candidates.isEmpty()) return@session null
            // Never guess between two pending operations on the same profile.
            val seq = candidates.single()
            val payload = reader.read(channel, Es10.tlv(0xBF2B, Es10.tlv(0xA0, Es10.tlv(0x80, seq))))
            val list = Es10.root(payload, 0xBF2B).single().also { require(it.tag == 0xA0) }
            val notification = list.children().single()
            val meta = when (notification.tag) {
                0xBF37 -> notification.children().single { it.tag == 0xBF27 }.children().single { it.tag == 0xBF2F }
                0x30 -> notification.children().single { it.tag == 0xBF2F }
                else -> error("未知运营商通知")
            }.children()
            require(meta.single { it.tag == 0x80 }.value.contentEquals(seq))
            require(matches(meta.single { it.tag == 0x5A }.value))
            require(meta.single { it.tag == 0x81 }.value.getOrNull(1)?.toInt()?.and(255) == operation)
            PendingNotification(seq, meta.single { it.tag == 0x0C }.value.toString(Charsets.UTF_8), notification.encoded)
        } ?: return@runCatching true
        check(authorized())
        val fingerprint = PrivateStore.hash(b64(pending.payload))
        if (!delivered(fingerprint)) {
            server.post(pending.host, "handleNotification", mapOf("pendingNotification" to b64(pending.payload)), allowEmpty = true)
            // An interrupted local acknowledgement must not resubmit a known successful POST.
            recordDelivery(fingerprint)
        }
        reader.session(slot, provisioning = true) { channel ->
            checkCard(channel)
            // A different manager may already have acknowledged this receipt.
            if (sequences(channel).none { it.contentEquals(pending.sequence) }) return@session
            check(authorized())
            val ack = reader.read(channel, Es10.tlv(0xBF30, Es10.tlv(0x80, pending.sequence)))
            check(Es10.result(ack, 0xBF30) == 0)
        }
        true
    }.getOrDefault(false)

    companion object {
        internal fun notificationSequences(data: ByteArray, rawIccid: ByteArray, operation: Int) =
            notificationSequences(data, operation) { it.contentEquals(rawIccid) }

        internal fun notificationSequences(data: ByteArray, operation: Int, matches: (ByteArray) -> Boolean): List<ByteArray> {
            val listed = Es10.root(data, 0xBF28).single()
            check(listed.tag == 0xA0)
            return listed.children().mapNotNull { item ->
                val fields = item.children()
                val iccid = fields.singleOrNull { it.tag == 0x5A }?.value
                val mask = fields.singleOrNull { it.tag == 0x81 }?.value
                val number = fields.singleOrNull { it.tag == 0x80 }?.value
                number?.takeIf { iccid != null && matches(iccid) && mask != null && mask.size >= 2 &&
                    (mask[1].toInt() and 255) == operation && it.size in 1..5 }
            }
        }

        private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
        private fun JsonObject.der(key: String, tag: Int): ByteArray {
            val value = Base64.decode(get(key).asString, Base64.DEFAULT)
            require(Es10.parse(value).single().tag == tag)
            return value
        }

        /** Keep signed package bytes intact and split only at the boundaries specified by SGP.22. */
        fun packageSegments(packageBytes: ByteArray): List<ByteArray> {
            val root = Es10.parse(packageBytes).single()
            require(root.tag == 0xBF36)
            val fields = root.children()
            require(fields.map { it.tag } in listOf(listOf(0xBF23, 0xA0, 0xA1, 0xA3), listOf(0xBF23, 0xA0, 0xA1, 0xA2, 0xA3)))
            return buildList {
                add(root.header + fields.first().encoded)
                for (field in fields.drop(1)) {
                    val values = field.children()
                    val tag = when (field.tag) { 0xA1 -> 0x88; 0xA3 -> 0x86; else -> 0x87 }
                    require(values.isNotEmpty() && values.all { it.tag == tag })
                    if (field.tag == 0xA0 || field.tag == 0xA2) {
                        add(field.header + values.first().encoded)
                        values.drop(1).forEach { add(it.encoded) }
                    } else {
                        add(field.header)
                        values.forEach { add(it.encoded) }
                    }
                }
            }
        }
    }
}

