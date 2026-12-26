package me.capcom.smsgateway.modules.esim

/** Restricted ES10c commands, following the encodings used by NekokoLPA2 (MIT). */
internal object Es10 {
    fun hex(value: ByteArray) = value.joinToString("") { "%02X".format(it.toInt() and 255) }
    fun bytes(value: String): ByteArray {
        require(value.length % 2 == 0 && value.matches(Regex("[0-9a-fA-F]*")))
        return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    private fun bv(value: Int) = value.toByte()
    fun tlv(tag: Int, value: ByteArray): ByteArray {
        require(value.size <= 0xFFFFFF)
        val tagBytes = if (tag > 255) byteArrayOf(bv(tag shr 8), bv(tag)) else byteArrayOf(bv(tag))
        val length = when { value.size < 128 -> byteArrayOf(bv(value.size)); value.size < 256 -> byteArrayOf(bv(129), bv(value.size)); value.size < 65536 -> byteArrayOf(bv(130), bv(value.size shr 8), bv(value.size)); else -> byteArrayOf(bv(131), bv(value.size shr 16), bv(value.size shr 8), bv(value.size)) }
        return tagBytes + length + value
    }
    val eid = bytes("BF3E035C015A")
    val profiles = bytes("BF2D095C075A9F7090919295")
    const val aid = "A0000005591010FFFFFFFF8900000100"
    fun enable(rawIccid: ByteArray): ByteArray {
        require(rawIccid.size == 10)
        return tlv(0xBF31, tlv(0xA0, tlv(0x5A, rawIccid)) + bytes("8101FF"))
    }
    fun setNickname(rawIccid: ByteArray, nickname: String): ByteArray {
        require(rawIccid.size == 10 && nickname.codePointCount(0, nickname.length) <= 64)
        return tlv(0xBF29, tlv(0x5A, rawIccid) + tlv(0x90, nickname.toByteArray(Charsets.UTF_8)))
    }
    fun delete(rawIccid: ByteArray): ByteArray {
        require(rawIccid.size == 10)
        return tlv(0xBF33, tlv(0x5A, rawIccid))
    }
    fun command(data: ByteArray, last: Boolean = true, sequence: Int = 0): String {
        require(data.size in 1..255)
        require(sequence in 0..255)
        return hex(byteArrayOf(bv(0x80), bv(0xE2), bv(if (last) 0x91 else 0x11), bv(sequence), bv(data.size)) + data)
    }

    data class Node(val tag: Int, val value: ByteArray, val header: ByteArray) {
        val encoded get() = header + value
        fun children() = parse(value)
    }
    fun parse(data: ByteArray): List<Node> {
        require(data.size <= 4 * 1024 * 1024)
        var offset = 0
        fun read(): Int {
            require(offset < data.size) { "读卡响应不完整" }
            return data[offset++].toInt() and 255
        }
        val nodes = mutableListOf<Node>()
        while (offset < data.size) {
            val start = offset
            var tag = read()
            if (tag and 31 == 31) {
                var count = 0
                do {
                    val next = read()
                    require(++count <= 2)
                    tag = (tag shl 8) or next
                } while (next and 128 != 0)
            }
            var length = read()
            if (length and 128 != 0) {
                val count = length and 127
                require(count in 1..3)
                length = 0
                repeat(count) { length = (length shl 8) or read() }
            }
            require(length <= data.size - offset)
            nodes.add(Node(tag, data.copyOfRange(offset, offset + length), data.copyOfRange(start, offset)))
            offset += length
        }
        return nodes
    }
    fun root(data: ByteArray, tag: Int): List<Node> {
        val node = parse(data).single()
        require(node.tag == tag) { "卡片响应类型不符" }
        return node.children()
    }
    fun readEid(data: ByteArray): String {
        val value = root(data, 0xBF3E).single { it.tag == 0x5A }.value
        require(value.size == 16 && hex(value).matches(Regex("[0-9]{32}")))
        return hex(value)
    }
    data class Profile(
        val rawIccid: ByteArray, val iccid: String, val name: String, val provider: String,
        val enabled: Boolean, val operational: Boolean, val labels: List<String>, val dates: List<EsimNickname.DateTag>, val rawNickname: String
    )
    fun readProfiles(data: ByteArray): List<Profile> {
        val container = root(data, 0xBF2D).single()
        require(container.tag == 0xA0) { "读取配置列表失败" }
        return container.children().map { node ->
            require(node.tag == 0xE3)
            val fields = node.children()
            fun field(tag: Int) = fields.singleOrNull { it.tag == tag }?.value
            fun label(tag: Int) = field(tag)?.toString(Charsets.UTF_8)?.filterNot(Char::isISOControl)?.take(100).orEmpty()
            val raw = requireNotNull(field(0x5A))
            val iccid = decodeIccid(raw)
            // Some physical eUICCs store 18-digit profile identifiers padded to ten BCD bytes.
            require(raw.size == 10 && iccid.matches(Regex("[0-9]{18,20}")))
            val state = requireNotNull(field(0x9F70)).single().toInt()
            require(state in 0..1) { "配置状态未知" }
            val operational = field(0x95)?.singleOrNull()?.toInt() == 2
            val rawNickname = field(0x90)?.toString(Charsets.UTF_8).orEmpty()
            val nickname = EsimNickname.parse(rawNickname)
            val name = nickname.name.ifBlank { label(0x92) }.ifBlank { "eSIM " + iccid.takeLast(4) }
            Profile(raw, iccid, name, label(0x91), state == 1, operational, nickname.labels, nickname.dates, rawNickname)
        }.also { profiles -> require(profiles.map { it.iccid }.distinct().size == profiles.size) }
    }
    fun decodeIccid(raw: ByteArray): String = hex(raw).chunked(2).joinToString("") { it.reversed() }.trimEnd('F')
    fun result(data: ByteArray, tag: Int): Int =
        root(data, tag).single { it.tag == 0x80 }.value.single().toInt() and 255
    fun enableResult(data: ByteArray): Int = result(data, 0xBF31)
}
