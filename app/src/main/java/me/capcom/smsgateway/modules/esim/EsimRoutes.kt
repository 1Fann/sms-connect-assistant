package me.capcom.smsgateway.modules.esim

import android.content.Context
import com.google.gson.JsonParser
import me.capcom.smsgateway.modules.iphone.limitedBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import me.capcom.smsgateway.modules.iphone.IphoneService
import me.capcom.smsgateway.modules.iphone.PrivateStore
import me.capcom.smsgateway.modules.iphone.WindowLimit
import me.capcom.smsgateway.modules.iphone.json

/** A separate installation and authorization, on the existing trusted HTTPS origin. */
internal fun Route.esimRoutes(context: Context, store: PrivateStore, pairingLimit: WindowLimit) {
    val manager = EsimManager.get(context)
    val limit = WindowLimit(90, 60_000)
    val readLimit = WindowLimit(15, 60_000)
    val actionLimit = WindowLimit(6, 60_000)
    val cookie = "__Host-esim"
    val refreshCookie = "__Host-esim-refresh"
    val pairCookie = "__Host-esim-pair"
    fun authorized(call: ApplicationCall): Boolean =
        store.install(call.request.cookies[cookie].orEmpty(), "esim")?.let {
            it.allows("esim.manage") && it.allows("device:server")
        } == true
    fun credentials(call: ApplicationCall, access: String, refresh: String) {
        call.response.headers.append("Set-Cookie", "$cookie=$access; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=43200")
        call.response.headers.append("Set-Cookie", "$refreshCookie=$refresh; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=2592000")
    }
    fun authorization(call: ApplicationCall): () -> Boolean {
        val token = call.request.cookies[cookie].orEmpty()
        return { runCatching { store.install(token, "esim")?.let { it.allows("esim.manage") && it.allows("device:server") } == true }.getOrDefault(false) }
    }
    val hexId = Regex("[a-f0-9]{64}")
    data class MetadataEdit(val slot: Int, val card: String, val revision: String, val profile: String, val edit: (String) -> String)
    data class Selection(val payload: Map<String, String>, val card: String, val revision: String, val profile: String)
    suspend fun selection(call: ApplicationCall): Selection {
        val payload = call.json()
        val card = payload["card"].orEmpty()
        val revision = payload["revision"].orEmpty()
        val profile = payload["profile"].orEmpty()
        require(listOf(card, revision, profile).all { it.matches(hexId) })
        return Selection(payload, card, revision, profile)
    }
    route("/esim/api") {
        intercept(ApplicationCallPipeline.Plugins) {
            if (!limit.allow()) {
                call.respond(HttpStatusCode.TooManyRequests)
                finish()
            } else if (call.request.path() !in setOf("/esim/api/pair", "/esim/api/pair/finish", "/esim/api/refresh") && !authorized(call)) {
                call.respond(HttpStatusCode.Unauthorized)
                finish()
            }
        }
        post("pair") {
            if (!pairingLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val code = call.json()["code"].orEmpty()
            val token = IphoneService.requestPair(code, "互联 eSIM", "esim")
                ?: return@post call.respond(HttpStatusCode.Forbidden)
            call.response.headers.append("Set-Cookie", "$pairCookie=$token; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=180")
            call.respond(mapOf("status" to "pending"))
        }
        post("pair/finish") {
            val approved = IphoneService.consumeApproval(call.request.cookies[pairCookie].orEmpty(), "esim")
                ?: return@post call.respond(HttpStatusCode.Accepted, mapOf("status" to "pending"))
            val access = PrivateStore.token()
            store.authorize(access, approved)
            credentials(call, access, store.issueRefresh(access))
            call.respond(mapOf("status" to "ok"))
        }
        post("refresh") {
            val pair = store.rotate(call.request.cookies[refreshCookie].orEmpty(), "esim")
                ?: return@post call.respond(HttpStatusCode.Unauthorized)
            credentials(call, pair.first, pair.second)
            call.respond(mapOf("ok" to true))
        }
        get("status") { call.respond(manager.status(parseSlot(call.request.queryParameters["slot"]))) }
        post("read") {
            if (!readLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            try {
                val slot = manager.refresh(parseSlot(call.json()["slot"]))
                call.respond(HttpStatusCode.Accepted, manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "读取失败")))
            }
        }
        post("switch") {
            if (!actionLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val (payload, card, revision, profile) = selection(call)
            val verify = authorization(call)
            try {
                val slot = manager.switchProfile(parseSlot(payload["slot"]), card, revision, profile, verify)
                call.respond(HttpStatusCode.Accepted, manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "切换失败")))
            }
        }
        post("number") {
            if (!actionLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val (payload, card, revision, profile) = selection(call)
            val number = when (payload["mode"]) {
                "system" -> null
                null -> requireNotNull(payload["number"])
                else -> throw IllegalArgumentException("未知号码操作")
            }
            try {
                val slot = manager.setNumber(parseSlot(payload["slot"]), card, revision, profile, number)
                call.respond(manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "保存失败")))
            }
        }
        post("metadata") {
            if (!actionLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val input = try {
                val body = JsonParser.parseString(call.limitedBody(4096)).asJsonObject
                fun text(key: String) = body.get(key)?.asString ?: throw IllegalArgumentException()
                val slot = requireNotNull(parseSlot(text("slot")))
                val card = text("card")
                val revision = text("revision")
                val profile = text("profile")
                require(listOf(card, revision, profile).all { it.matches(hexId) })
                val edit: (String) -> String = when (text("kind")) {
                    "name" -> {
                        val name = text("name")
                        EsimNickname.rename("", name).let { { raw: String -> EsimNickname.rename(raw, name) } }
                    }
                    "tags" -> {
                        val labels = body.getAsJsonArray("labels").map { it.asString }
                        val dates = body.getAsJsonArray("dates").map {
                            val date = it.asJsonObject
                            EsimNickname.DateTag(date.get("date").asString, date.get("note")?.asString)
                        }
                        EsimNickname.retag("", labels, dates).let { { raw: String -> EsimNickname.retag(raw, labels, dates) } }
                    }
                    else -> throw IllegalArgumentException()
                }
                MetadataEdit(slot, card, revision, profile, edit)
            } catch (e: Exception) {
                val message = (e as? IllegalArgumentException)?.message?.takeIf { it.any { ch -> ch in '一'..'龥' } }
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to (message ?: "名称或标签格式无效")))
            }
            try {
                val slot = manager.updateNickname(input.slot, input.card, input.revision, input.profile, input.edit, authorization(call))
                call.respond(HttpStatusCode.Accepted, manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "保存失败")))
            }
        }
        post("delete") {
            if (!actionLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val (payload, card, revision, profile) = selection(call)
            if (payload["confirm"] != "delete") return@post call.respond(HttpStatusCode.BadRequest)
            val verify = authorization(call)
            try {
                val slot = manager.deleteProfile(parseSlot(payload["slot"]), card, revision, profile, verify)
                call.respond(HttpStatusCode.Accepted, manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "删除失败")))
            }
        }
        post("download") {
            if (!actionLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val payload = call.json()
            val card = payload["card"].orEmpty()
            val revision = payload["revision"].orEmpty()
            require(listOf(card, revision).all { it.matches(hexId) })
            val code = try {
                ActivationCode.parse(payload["activationCode"].orEmpty(), payload["confirmationCode"].orEmpty())
            } catch (e: IllegalArgumentException) {
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to (e.message ?: "激活码格式无效")))
            }
            val verify = authorization(call)
            try {
                val slot = manager.download(parseSlot(payload["slot"]), card, revision, code, verify)
                call.respond(HttpStatusCode.Accepted, manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "下载失败")))
            }
        }
        for (action in listOf("receipt", "review")) post(action) {
            if (!actionLimit.allow()) return@post call.respond(HttpStatusCode.TooManyRequests)
            val payload = call.json()
            val slot = requireNotNull(parseSlot(payload["slot"]))
            val card = payload["card"].orEmpty()
            val revision = payload["revision"].orEmpty()
            require(card.matches(hexId) && revision.matches(hexId) && payload["confirm"] == action)
            try {
                val verify = authorization(call)
                if (action == "review") manager.review(slot, card, revision, verify)
                else manager.retryReceipt(slot, card, revision, verify)
                call.respond(HttpStatusCode.Accepted, manager.status(slot))
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to (e.message ?: "未能核实操作")))
            }
        }
        post("logout") {
            store.logout(call.request.cookies[cookie].orEmpty())
            for (name in listOf(cookie, refreshCookie, pairCookie))
                call.response.headers.append("Set-Cookie", "$name=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0")
            call.respond(mapOf("ok" to true))
        }
    }
}

private fun parseSlot(value: String?): Int? {
    if (value == null) return null
    return value.toIntOrNull()?.takeIf { it in 1..2 } ?: throw IllegalArgumentException("无效卡槽")
}
