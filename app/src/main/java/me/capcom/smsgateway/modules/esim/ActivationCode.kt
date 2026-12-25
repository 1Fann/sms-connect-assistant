package me.capcom.smsgateway.modules.esim

import java.util.Locale

internal class ActivationCode private constructor(
    val host: String, val matchingId: String, val oid: String?, val confirmationCode: String?
) {
    companion object {
        private val domain = Regex("(?=.{4,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{1,62}")
        fun host(value: String): String = value.trim().lowercase(Locale.ROOT).also {
            require(domain.matches(it) && !it.endsWith(".localhost") && !it.endsWith(".local")) { "请输入运营商提供的有效服务器域名" }
        }

        fun parse(raw: String, confirmation: String): ActivationCode {
            val parts = raw.trim().split('$')
            require(parts.size in 3..5 && (parts[0].equals("LPA:1", true) || parts[0] == "1")) { "请输入运营商提供的 LPA 激活码" }
            require(parts[2].length <= 512 && parts[2].all { it.code in 33..126 }) { "匹配码格式无效" }
            val oid = parts.getOrNull(3)?.takeIf(String::isNotEmpty)
            require(oid == null || (oid.length <= 100 && oid.matches(Regex("[0-9]+(?:\\.[0-9]+)+")))) { "激活码中的运营商标识无效" }
            val entered = confirmation.trim().ifEmpty { parts.getOrNull(4)?.takeUnless { it == "1" }.orEmpty() }
            require(entered.length <= 64 && entered.all { it.code in 33..126 }) { "确认码格式无效" }
            return ActivationCode(host(parts[1]), parts[2], oid, entered.takeIf(String::isNotEmpty))
        }
    }
}

