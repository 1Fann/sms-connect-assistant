package me.capcom.smsgateway.modules.esim

import java.time.LocalDate

/** The 9eSIM app stores text and date tags inside the on-card nickname. */
internal data class EsimNickname(val name: String, val labels: List<String>, val dates: List<DateTag>) {
    data class DateTag(val date: String, val note: String?)

    companion object {
        // 9eSIM's newer nicknames use a newline before tags; older ones use spaces.
        private val token = Regex("""(?<![A-Za-z0-9_])([td]):([^\s]+)""", RegexOption.IGNORE_CASE)
        private val whitespace = Regex("""\s+""")

        private fun clean(value: String): String =
            value.map { if (it.isISOControl()) ' ' else it }.joinToString("")
                .trim().replace(whitespace, " ").take(100)

        private fun tagText(value: String): String =
            clean(value.replace('\u0011', ' ').replace('\u0003', ':'))

        fun parse(value: String): EsimNickname {
            val labels = mutableListOf<String>()
            val dates = mutableListOf<DateTag>()
            val name = token.replace(value) { match ->
                val content = match.groupValues[2]
                if (match.groupValues[1].equals("t", ignoreCase = true)) {
                    tagText(content).takeIf(String::isNotBlank)?.let(labels::add)
                } else {
                    val parts = content.split(':', limit = 2)
                    val date = decodeDate(parts[0])
                    if (date != null) {
                        val note = parts.getOrNull(1)?.let(::tagText)?.takeIf(String::isNotBlank)
                        dates.add(DateTag(date, note))
                    } else {
                        tagText(content).takeIf(String::isNotBlank)?.let { labels.add("日期 $it") }
                    }
                }
                " "
            }
            return EsimNickname(clean(name), labels.distinct(), dates.distinct().sortedBy { it.date })
        }

        fun rename(raw: String, name: String): String =
            assemble(validName(name), token.findAll(raw).map { it.value }.toList())

        fun retag(raw: String, labels: List<String>, dates: List<DateTag>): String {
            val tags = labels.map { "t:" + escape(it.trim().also { label -> require(label.isNotBlank()) { "标签不能为空" } }) } +
                dates.map { tag ->
                    val date = runCatching { LocalDate.parse(tag.date) }.getOrNull()
                    require(date != null && date.year in 2000..2100) { "请选择有效的标签日期" }
                    val encoded = date.toString().replace("-", "").let { if (date.year < 2100) it.drop(2) else it }
                    "d:" + encoded + tag.note.orEmpty().trim().takeIf(String::isNotEmpty)
                        ?.let { ":" + escape(it) }.orEmpty()
                }
            return assemble(parse(raw).name, tags.distinct())
        }

        private fun validName(name: String): String {
            val value = name.trim()
            require(!token.containsMatchIn(value)) { "请使用「管理标签」添加文字或日期标签" }
            require(value.none(Char::isISOControl)) { "名称不能包含控制字符" }
            return value
        }

        private fun escape(value: String): String {
            require(value.none(Char::isISOControl)) { "标签不能包含控制字符" }
            return value.replace(' ', '\u0011').replace(':', '\u0003')
        }

        private fun assemble(name: String, tags: List<String>): String =
            listOf(name, tags.joinToString(" ")).filter(String::isNotEmpty).joinToString("\n").also {
                require(it.codePointCount(0, it.length) <= 64) { "名称和标签合计最多 64 个字符，请缩短后重试" }
            }

        private fun decodeDate(raw: String): String? {
            if (raw.length !in setOf(6, 8) || raw.any { it !in '0'..'9' }) return null
            val date = if (raw.length == 6) "20$raw" else raw
            return runCatching {
                LocalDate.of(date.substring(0, 4).toInt(), date.substring(4, 6).toInt(), date.substring(6).toInt()).toString()
            }.getOrNull()
        }
    }
}

