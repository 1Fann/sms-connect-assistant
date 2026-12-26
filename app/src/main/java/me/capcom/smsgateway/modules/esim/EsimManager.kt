package me.capcom.smsgateway.modules.esim

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.google.i18n.phonenumbers.PhoneNumberUtil
import me.capcom.smsgateway.helpers.SubscriptionsHelper
import me.capcom.smsgateway.modules.iphone.PrivateStore
import java.util.Locale
import java.util.concurrent.Executors

/** The remote client can read installed profiles, label their numbers and enable one profile. */
internal class EsimManager(private val context: Context) {
    private val prefs = context.getSharedPreferences("commlink-esim", 0)
    private val reader = EsimReader(context)
    private val executor = Executors.newSingleThreadExecutor()

    data class ProfileView(
        val id: String, val name: String, val provider: String, val last4: String,
        val enabled: Boolean, val switchable: Boolean, val iccid: String,
        val systemNumber: String?, val manualNumber: String?, val systemNumberCurrent: Boolean,
        val labels: List<String>, val dates: List<EsimNickname.DateTag>, val nickname: String
    )
    data class CardView(val card: String, val revision: String, val slot: Int, val profiles: List<ProfileView>)
    data class State(
        val state: String, val message: String, val card: CardView? = null,
        val slot: Int = 0, val allowedSlots: List<Int> = emptyList(), val busySlot: Int? = null,
        val provisioning: Boolean = false
    )
    private data class Snapshot(val eid: String, val profiles: List<Es10.Profile>) {
        val card get() = PrivateStore.hash(eid)
        val revision get() = PrivateStore.hash(eid + profiles.sortedBy { it.iccid }.joinToString("|") { it.iccid + ":" + it.enabled + ":" + it.operational + ":" + PrivateStore.hash(it.rawNickname) })
        fun id(profile: Es10.Profile) = PrivateStore.hash(eid + ":" + profile.iccid)
    }

    // Old versions stored a single authorized slot. Do not expand old grants implicitly.
    private fun mode(): Int = if (!prefs.getBoolean("enabled", false)) 0
        else prefs.getInt("slot-mode", prefs.getInt("slot", 0)).coerceIn(0, 3)
    private fun allowedSlots(): List<Int> = when (mode()) {
        1 -> listOf(1)
        2 -> listOf(2)
        3 -> listOf(1, 2)
        else -> emptyList()
    }
    private fun preferredSlot(): Int {
        val allowed = allowedSlots()
        return prefs.getInt("slot", 0).takeIf { it in allowed } ?: allowed.firstOrNull() ?: 0
    }
    private fun pendingSlot(): Int? = if (prefs.getBoolean("inflight", false))
        prefs.getInt("inflight-slot", preferredSlot()).takeIf { it in 1..2 } else null

    private var current = State("idle", "请选择读取配置")
    private var busySlot: Int? = null

    @Synchronized fun status(requestedSlot: Int? = null): State {
        val allowed = allowedSlots()
        val slot = requestedSlot ?: preferredSlot()
        val state = when {
            slot !in allowed -> State("disabled", if (allowed.isEmpty()) "请先在安卓开启 eSIM 远程管理" else "请在安卓授权此卡槽")
            busySlot != null && busySlot != slot -> State("busy", "卡槽 ${busySlot} 正在操作，请稍候")
            current.slot == slot -> current
            pendingSlot() == slot -> State("unknown", "上次 eSIM 操作结果未知，请重新读卡核实")
            else -> State("idle", "请选择读取配置")
        }
        val visibleCard = state.card?.let { card ->
            card.copy(profiles = card.profiles.map {
                if (it.manualNumber == "") it.copy(systemNumber = null, systemNumberCurrent = false) else it
            })
        }
        return state.copy(card = visibleCard, slot = slot, allowedSlots = allowed, busySlot = busySlot,
            provisioning = state.state == "ready" && reader.supportsProvisioning())
    }

    @Synchronized fun configure(selectedMode: Int) {
        require(selectedMode in 0..3)
        check(busySlot == null) { "请等待当前操作结束" }
        val preferred = when (selectedMode) {
            3 -> preferredSlot().takeIf { it in 1..2 } ?: 1
            else -> selectedMode
        }
        check(prefs.edit().putBoolean("enabled", selectedMode != 0).putInt("slot-mode", selectedMode).putInt("slot", preferred).commit())
        current = State("idle", "请选择读取配置")
    }
    @Synchronized fun configuredMode() = mode()

    private fun snapshot(channel: String) = Snapshot(
        Es10.readEid(reader.read(channel, Es10.eid)),
        Es10.readProfiles(reader.read(channel, Es10.profiles))
    )

    private fun phoneFormat(raw: String, region: String): String? = runCatching {
        val util = PhoneNumberUtil.getInstance()
        val number = util.parse(raw, region)
        if (util.isValidNumber(number)) util.format(number, PhoneNumberUtil.PhoneNumberFormat.INTERNATIONAL) else null
    }.getOrNull()

    /**
     * Associate a system number only when the subscription's ICCID matches the enabled profile.
     * Carrier-supplied numbers are sometimes absent. User-entered labels remain specific to the eUICC/profile.
     */
    private fun systemPhone(slot: Int, profile: Es10.Profile): String? {
        if (!profile.enabled) return null
        val privileged = reader.lineInfo(slot)
        if (privileged != null && privileged.iccid.trimEnd('F', 'f') == profile.iccid) {
            phoneFormat(privileged.number, privileged.region.uppercase(Locale.ROOT).ifBlank { "ZZ" })?.let { return it }
        }
        return runCatching {
            val sim = SubscriptionsHelper.getActiveSimCards(context).singleOrNull { it.simNumber == slot } ?: return null
            if (sim.iccid?.trimEnd('F', 'f') != profile.iccid) return null
            val raw = sim.phoneNumber ?: return null
            val subscription = SubscriptionsHelper.getSubscriptionId(context, slot - 1) ?: return null
            val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val region = telephony.createForSubscriptionId(subscription).simCountryIso.orEmpty().uppercase(Locale.ROOT)
            phoneFormat(raw, region.ifBlank { "ZZ" })
        }.getOrNull()
    }

    private fun Snapshot.view(slot: Int): CardView = CardView(card, revision, slot, profiles.map {
        val id = id(it)
        val liveNumber = systemPhone(slot, it)
        if (liveNumber != null && liveNumber != prefs.getString("learned-number-$id", null)) {
            prefs.edit().putString("learned-number-$id", liveNumber).apply()
        }
        ProfileView(id, it.name, it.provider, it.iccid.takeLast(4), it.enabled, it.operational, it.iccid,
            liveNumber ?: prefs.getString("learned-number-$id", null), prefs.getString("number-$id", null),
            liveNumber != null, it.labels, it.dates, EsimNickname.parse(it.rawNickname).name)
    })

    private fun checkConfigured(requestedSlot: Int?): Int {
        check(android.os.Build.VERSION.SDK_INT >= 28) { "读卡助手需要 Android 9 或以上" }
        val slot = requestedSlot ?: preferredSlot()
        check(slot in allowedSlots()) { "请先在安卓授权此卡槽" }
        check(reader.available()) { "未检测到 OTBridge，请先在安卓完成读卡配置" }
        check(busySlot == null) { "当前操作尚未结束" }
        return slot
    }

    @Synchronized private fun finish(result: State) {
        current = result
        busySlot = null
    }

    @Synchronized fun refresh(requestedSlot: Int? = null): Int {
        val slot = checkConfigured(requestedSlot)
        busySlot = slot
        current = State("reading", "正在读取卡内配置", slot = slot)
        executor.execute {
            try {
                val view = reader.session(slot) { snapshot(it).view(slot) }
                if (pendingSlot() == slot) prefs.edit().putBoolean("inflight", false).remove("inflight-slot").commit()
                finish(State("ready", "已读取卡内配置", view, slot))
            } catch (e: Exception) {
                finish(State("error", e.message ?: "读取失败", slot = slot))
            }
        }
        return slot
    }

    @Suppress("DEPRECATION")
    private fun ensureSwitchSafe() {
        check(context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) { "需要手机状态权限" }
        val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val subs = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        check(telephony.callState == TelephonyManager.CALL_STATE_IDLE &&
            subs.activeSubscriptionInfoList.orEmpty().all { telephony.createForSubscriptionId(it.subscriptionId).callState == TelephonyManager.CALL_STATE_IDLE }
        ) { "通话期间不能切换 eSIM" }
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        check(caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            "请让安卓连接稳定的 Wi-Fi 后再切换，避免失去远程连接"
        }
    }

    private fun checkedView(slot: Int, card: String, revision: String, profile: String? = null): CardView {
        val view = current.card
        check(current.state == "ready" && view != null && view.slot == slot && view.card == card && view.revision == revision) {
            "配置已变化，请重新读取"
        }
        check(profile == null || view.profiles.any { it.id == profile }) { "找不到所选配置" }
        return view
    }

    @Synchronized fun setNumber(requestedSlot: Int?, card: String, revision: String, profile: String, raw: String?): Int {
        val slot = checkConfigured(requestedSlot)
        val view = checkedView(slot, card, revision, profile)
        val formatted = raw?.trim()?.let { value ->
            if (value.isEmpty()) "" else {
                check(value.startsWith("+") && value.length <= 40) { "手机号请以 +国家区号 开头" }
                phoneFormat(value, "ZZ") ?: error("请填写有效的国际电话号码")
            }
        }
        // An empty override hides the number. Null restores the detected number.
        check(prefs.edit().putString("number-$profile", formatted).commit()) { "保存号码失败" }
        current = current.copy(card = view.copy(profiles = view.profiles.map {
            if (it.id == profile) it.copy(manualNumber = formatted) else it
        }))
        return slot
    }

    @Synchronized fun updateNickname(
        requestedSlot: Int?, card: String, revision: String, profile: String,
        transform: (String) -> String, authorized: () -> Boolean
    ): Int {
        val slot = checkConfigured(requestedSlot)
        val view = checkedView(slot, card, revision, profile)
        check(reader.supportsProvisioning()) { "请更新安卓 eSIM 读卡助手" }
        check(pendingSlot() == null) { "请先读取上次操作的卡槽，核实结果" }
        check(authorized()) { "当前授权已失效" }
        beginCardChange(slot, "editing", "正在保存卡片名称和标签", view)
        executor.execute {
            var submitted = false
            var rejected = false
            var expected = ""
            try {
                val alreadyCurrent = reader.session(slot, provisioning = true) { channel ->
                    val actual = snapshot(channel)
                    check(actual.card == card && actual.revision == revision) { "卡片或配置已变化，请重新读取" }
                    val target = actual.profiles.single { actual.id(it) == profile }
                    expected = transform(target.rawNickname)
                    if (target.rawNickname == expected) return@session true
                    check(authorized() && slot in allowedSlots()) { "当前授权已失效" }
                    markCardChange(slot)
                    submitted = true
                    val response = reader.storeData(channel, Es10.setNickname(target.rawIccid, expected))
                    if (response.isNotEmpty() && Es10.result(response, 0xBF29) != 0) {
                        rejected = true
                        error("eSIM 拒绝保存名称或标签")
                    }
                    false
                }
                if (alreadyCurrent) {
                    finish(State("ready", "名称和标签已保存", view, slot))
                    return@execute
                }
            } catch (e: Exception) {
                if (!submitted || rejected) {
                    if (submitted) clearCardChange()
                    finish(State("error", e.message ?: "未能保存名称和标签", view, slot))
                    return@execute
                }
            }
            // A successful response can be lost while the SIM channel resets. Read it back once per attempt.
            repeat(3) { attempt ->
                if (attempt > 0) Thread.sleep(1000L)
                val actual = runCatching { reader.session(slot) { snapshot(it) } }.getOrNull() ?: return@repeat
                if (actual.card == card && actual.profiles.any { actual.id(it) == profile && it.rawNickname == expected }) {
                    clearCardChange()
                    finish(State("ready", "名称和标签已写入 eSIM", actual.view(slot), slot))
                    return@execute
                }
            }
            finish(State("unknown", "未能确认保存结果，请重新读取卡内配置", slot = slot))
        }
        return slot
    }

    @Synchronized fun switchProfile(requestedSlot: Int?, card: String, revision: String, profile: String, authorized: () -> Boolean): Int {
        val targetSlot = checkConfigured(requestedSlot)
        val view = checkedView(targetSlot, card, revision, profile)
        check(pendingSlot() == null) { "请先读取上次操作的卡槽，核实结果" }
        check(view.profiles.any { it.id == profile && it.switchable && !it.enabled }) { "所选配置不可切换" }
        ensureSwitchSafe()
        check(authorized()) { "当前授权已失效" }
        check(prefs.edit().putBoolean("inflight", true).putInt("inflight-slot", targetSlot).commit()) { "无法保存切换状态" }
        busySlot = targetSlot
        current = State("switching", "正在切换，请等待卡片重新注册", view, targetSlot)
        executor.execute {
            var submitted = false
            var rejected = false
            try {
                reader.session(targetSlot) { channel ->
                    val actual = snapshot(channel)
                    check(actual.card == card && actual.revision == revision) { "卡片或配置已变化，请重新读取" }
                    val target = actual.profiles.single { actual.id(it) == profile }
                    check(target.operational && !target.enabled)
                    ensureSwitchSafe()
                    check(authorized() && targetSlot in allowedSlots()) { "当前授权已失效" }
                    submitted = true
                    val reply = reader.send(channel, Es10.enable(target.rawIccid))
                    if (reply.sw == 0x9000) {
                        val result = Es10.enableResult(reply.data)
                        if (result != 0) {
                            rejected = true
                            error("卡片拒绝切换，结果码 $result")
                        }
                    } else check(reply.sw shr 8 == 0x91) { "切换响应不明确" }
                }
            } catch (e: Exception) {
                if (!submitted || rejected) {
                    prefs.edit().putBoolean("inflight", false).remove("inflight-slot").commit()
                    finish(State("error", e.message ?: "切换未执行", slot = targetSlot))
                    return@execute
                }
                // A REFRESH can disconnect the card before its response is received.
                // Read back only, never resend the switch.
            }
            repeat(7) { attempt ->
                Thread.sleep(if (attempt == 0) 3000L else 5000L)
                val found = runCatching { reader.session(targetSlot) { snapshot(it) } }.getOrNull() ?: return@repeat
                if (found.card != card) {
                    finish(State("unknown", "卡片已变化，无法确认切换结果", slot = targetSlot))
                    return@execute
                }
                if (found.profiles.any { found.id(it) == profile && it.enabled }) {
                    prefs.edit().putBoolean("inflight", false).remove("inflight-slot").commit()
                    finish(State("ready", "已确认目标 eSIM 启用，运营商网络注册以安卓为准", found.view(targetSlot), targetSlot))
                    return@execute
                }
            }
            finish(State("unknown", "切换结果未确认，请重新读取配置后检查。", slot = targetSlot))
        }
        return targetSlot
    }

    private fun checkWrite(clear: () -> Boolean) {
        check(reader.supportsProvisioning()) { "请更新安卓 eSIM 读卡助手" }
        check(pendingSlot() == null) { "请先读取上次操作的卡槽，核实结果" }
        ensureSwitchSafe()
        check(clear()) { "当前授权已失效" }
    }

    @Synchronized private fun beginCardChange(slot: Int, state: String, message: String, view: CardView) {
        busySlot = slot
        current = State(state, message, view, slot)
    }

    private fun markCardChange(slot: Int) {
        check(prefs.edit().putBoolean("inflight", true).putInt("inflight-slot", slot).commit()) { "无法保存 eSIM 操作状态" }
    }

    private fun clearCardChange() {
        prefs.edit().putBoolean("inflight", false).remove("inflight-slot").commit()
    }

    @Synchronized private fun progress(slot: Int, message: String) {
        if (busySlot == slot) current = current.copy(message = message)
    }

    @Synchronized fun deleteProfile(requestedSlot: Int?, card: String, revision: String, profile: String, authorized: () -> Boolean): Int {
        val slot = checkConfigured(requestedSlot)
        val view = checkedView(slot, card, revision, profile)
        check(view.profiles.any { it.id == profile && !it.enabled && it.switchable }) { "只能删除未启用的运营商配置" }
        checkWrite(authorized)
        beginCardChange(slot, "deleting", "正在核对要删除的配置", view)
        executor.execute {
            var sent = false
            var refused = false
            var raw: ByteArray? = null
            try {
                reader.session(slot, provisioning = true) { channel ->
                    val actual = snapshot(channel)
                    check(actual.card == card && actual.revision == revision) { "卡片或配置已变化，请重新读取" }
                    val target = actual.profiles.single { actual.id(it) == profile }
                    check(!target.enabled && target.operational) { "只能删除未启用的运营商配置" }
                    ensureSwitchSafe()
                    check(authorized() && slot in allowedSlots()) { "当前授权已失效" }
                    markCardChange(slot)
                    raw = target.rawIccid
                    sent = true
                    val response = reader.send(channel, Es10.delete(target.rawIccid))
                    if (response.sw == 0x9000 && Es10.result(response.data, 0xBF33) != 0) {
                        refused = true
                        error("卡片或运营商策略拒绝了删除")
                    }
                }
            } catch (e: Exception) {
                if (!sent || refused) {
                    if (sent) clearCardChange()
                    finish(State("error", e.message ?: "删除未执行", slot = slot))
                    return@execute
                }
            }
            verifyCardChange(slot, card, raw, "配置已删除", 0x10, authorized) { confirmed ->
                confirmed.profiles.none { confirmed.id(it) == profile }
            }
        }
        return slot
    }

    @Synchronized fun download(requestedSlot: Int?, card: String, revision: String, code: ActivationCode, authorized: () -> Boolean): Int {
        val slot = checkConfigured(requestedSlot)
        val view = checkedView(slot, card, revision)
        checkWrite(authorized)
        beginCardChange(slot, "downloading", "正在连接 eSIM 卡", view)
        executor.execute {
            var raw: ByteArray? = null
            try {
                val provisioning = EsimProvisioning(reader, SmdpClient(context))
                reader.session(slot, provisioning = true) { channel ->
                    val before = snapshot(channel)
                    check(before.card == card && before.revision == revision) { "卡片或配置已变化，请重新读取" }
                    provisioning.install(slot, channel, code, { progress(slot, it) }, {
                        check(authorized() && slot in allowedSlots()) { "当前授权已失效" }
                    }, { target ->
                        check(before.profiles.none { it.rawIccid.contentEquals(target) }) { "此 eSIM 配置已经安装" }
                        ensureSwitchSafe()
                        markCardChange(slot)
                        raw = target
                    })
                }
            } catch (e: Exception) {
                if (raw == null) {
                    // Never surface exceptions containing provider response bodies or activation data.
                    val message = (e as? IllegalStateException)?.message?.takeIf {
                        it.startsWith("运营商") || it.startsWith("无法") || it.startsWith("此") ||
                            it.startsWith("卡片") || it.startsWith("eSIM") || it.startsWith("当前") || it.startsWith("请")
                    }
                    finish(State("error", message ?: "下载未开始写卡，请核对激活码和安卓网络", slot = slot))
                    return@execute
                }
            }
            val expected = requireNotNull(raw)
            verifyCardChange(slot, card, expected, "eSIM 已下载，可在列表中选择启用", 0x80, authorized) { confirmed ->
                confirmed.profiles.any { it.rawIccid.contentEquals(expected) }
            }
        }
        return slot
    }

    private fun verifyCardChange(
        slot: Int, card: String, iccid: ByteArray?, success: String, notification: Int,
        authorized: () -> Boolean, confirmed: (Snapshot) -> Boolean
    ) {
        progress(slot, "正在重新读取卡片，核实操作结果")
        repeat(6) { attempt ->
            if (attempt > 0) Thread.sleep(3000L)
            val actual = runCatching { reader.session(slot) { snapshot(it) } }.getOrNull() ?: return@repeat
            if (actual.card != card) {
                finish(State("unknown", "卡片已变化，无法核实操作结果", slot = slot))
                return
            }
            if (confirmed(actual)) {
                clearCardChange()
                val notified = if (iccid == null || !authorized()) false else runCatching {
                    val provision = EsimProvisioning(reader, SmdpClient(context))
                    reader.session(slot, provisioning = true) { channel ->
                        check(Es10.readEid(reader.read(channel, Es10.eid)) == actual.eid)
                        provision.notify(channel, iccid, notification)
                    }
                }.getOrDefault(false)
                val message = if (notified) success else "$success。运营商回执待处理"
                finish(State("ready", message, actual.view(slot), slot))
                return
            }
        }
        finish(State("unknown", "结果未确认，请重新读取此卡槽核实，避免重复提交", slot = slot))
    }

    companion object {
        private var instance: EsimManager? = null
        @Synchronized fun get(context: Context) = instance ?: EsimManager(context.applicationContext).also { instance = it }
    }
}

