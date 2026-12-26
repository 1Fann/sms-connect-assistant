package me.capcom.smsgateway.modules.esim

import android.content.Context
import android.net.Uri
import android.os.Bundle

/** Local-only adapter to the upstream OTBridge provider. No APDU is accepted from a web client. */
internal class EsimReader(private val context: Context) {
    private val uri = Uri.parse("content://ee.nekoko.nbridge.provider")
    fun available() = context.packageManager.resolveContentProvider(uri.authority!!, 0) != null
    private fun call(method: String, extras: Bundle? = null): Bundle {
        check(available()) { "请先在安卓安装并启用兼容的 OTBridge 特权读卡助手" }
        val response = context.contentResolver.call(uri, method, null, extras)
        if (response?.getBoolean("ok") != true) {
            if (response?.getString("errorCode") == "NO_MANAGEMENT_APP") {
                error("未发现 eSIM 管理应用。普通 SIM 卡不支持读取配置。")
            }
            if (method == "connectLogicalChannel") error("无法打开读卡通道，请检查卡片状态或关闭其他读卡应用")
            error("读卡助手操作失败，请在安卓检查读卡权限及 SIM 状态")
        }
        return requireNotNull(response)
    }
    fun supportsProvisioning(): Boolean = runCatching {
        call("capabilities").getBoolean("provisioning")
    }.getOrDefault(false)

    fun slotStatus(slot: Int): SlotStatus = runCatching {
        val result = call("slotStatus", Bundle().apply { putInt("logicalSlot", slot - 1) })
        SlotStatus(result.getString("presence") ?: "unknown", result.getString("iccid").orEmpty(),
            result.getInt("service", -1), result.getBoolean("roaming"), result.getString("epoch"))
    }.getOrDefault(SlotStatus("unknown")) // Older bridge: no inference from the other SIM.

    fun tac(slot: Int): ByteArray {
        val raw = call("deviceTac", Bundle().apply { putInt("logicalSlot", slot - 1) }).getString("tac").orEmpty()
        check(raw.matches(Regex("[0-9]{8}"))) { "无法读取红米的设备型号标识" }
        return Es10.bytes(raw)
    }

    fun <T> session(slot: Int, provisioning: Boolean = false, operation: (String) -> T): T {
        when (slotStatus(slot).presence) {
            "absent" -> error("卡槽 $slot 未插卡")
            "fault" -> error("卡槽 $slot 的 SIM 卡异常，请在安卓检查")
            "locked" -> error("请先在安卓解锁卡槽 $slot 的 SIM 卡")
            "loading" -> error("卡槽 $slot 正在初始化，请稍后重试")
            "occupied" -> error("卡槽 $slot 正由其他应用读取，请先关闭其读卡会话")
        }
        val slots = call("listSlots").getParcelableArrayList<Bundle>("slots").orEmpty()
        val candidates = slots.filter {
            it.getString("transport") == "tmapi" && it.getBoolean("present") &&
                it.getInt("logicalSlotIndex", -1) == slot - 1
        }
        check(candidates.size == 1) { "未检测到所选卡槽的可用 SIM 卡" }
        val id = requireNotNull(candidates.single().getString("id"))
        val channel = call("connectLogicalChannel", Bundle().apply {
            putString("slotId", id)
            putInt("logicalSlot", slot - 1)
            putStringArrayList("aids", arrayListOf(Es10.aid))
            putBoolean("provisioning", provisioning)
        }).getString("connectionId") ?: error("读卡助手未返回有效通道")
        try {
            return operation(channel)
        } finally {
            runCatching { call("closeLogicalChannel", Bundle().apply { putString("connectionId", channel) }) }
        }
    }
    data class LineInfo(val iccid: String, val number: String, val region: String)
    fun lineInfo(slot: Int): LineInfo? = runCatching {
        val result = call("lineInfo", Bundle().apply { putInt("logicalSlot", slot - 1) })
        LineInfo(result.getString("iccid").orEmpty(), result.getString("number").orEmpty(), result.getString("region").orEmpty())
    }.getOrNull()

    data class Reply(val data: ByteArray, val sw: Int)
    fun send(channel: String, data: ByteArray): Reply = exchange(channel, Es10.command(data))

    private fun exchange(channel: String, apdu: String): Reply {
        var command = apdu
        var buffer = ByteArray(0)
        repeat(32) {
            val raw = call("transmitLogical", Bundle().apply {
                putString("connectionId", channel)
                putString("apdu", command)
            }).getString("responseApdu") ?: error("卡片无响应")
            val response = Es10.bytes(raw)
            require(response.size >= 2)
            buffer += response.copyOfRange(0, response.size - 2)
            require(buffer.size <= 65536)
            val sw = ((response[response.size - 2].toInt() and 255) shl 8) or (response.last().toInt() and 255)
            if (sw shr 8 != 0x61) return Reply(buffer, sw)
            command = "80C00000" + "%02X".format(sw and 255)
        }
        error("读卡响应过长")
    }
    fun storeData(channel: String, data: ByteArray, beforeBlock: () -> Unit = {}): ByteArray {
        val blockSize = 120
        require(data.isNotEmpty() && data.size <= blockSize * 256)
        var offset = 0
        var reply = Reply(byteArrayOf(), 0x9000)
        while (offset < data.size) {
            val end = minOf(offset + blockSize, data.size)
            beforeBlock()
            reply = exchange(channel, Es10.command(data.copyOfRange(offset, end), end == data.size, offset / blockSize))
            check(reply.sw == 0x9000) { "卡片拒绝安装指令，状态码 %04X".format(reply.sw) }
            offset = end
        }
        return reply.data
    }

    fun read(channel: String, data: ByteArray): ByteArray {
        val response = send(channel, data)
        check(response.sw == 0x9000) { "读卡失败，状态码 %04X".format(response.sw) }
        return response.data
    }
}
