package ee.nekoko.nbridge

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telephony.IccOpenLogicalChannelResponse
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.util.UUID

/** Privileged local adapter. Only authenticated CommLink, the verified 9eSIM app and local root may call it. */
class RestrictedBridgeProvider : ContentProvider() {
    private lateinit var bridge: TmapiBridge
    private lateinit var subscriptions: SubscriptionManager
    private lateinit var telephony: TelephonyManager
    private class NoManagementApp : IllegalStateException("No management application")
    private enum class Caller { COMMLINK, NEKOKO, DIAGNOSTIC }
    private data class Session(val caller: Caller, val slotId: String, val logicalSlot: Int, val subscription: Int, val manager: TelephonyManager, val channel: Int, val provisioning: Boolean)
    private data class SwitchRecovery(val logicalSlot: Int, val startedAt: Long)
    private val gate = java.lang.Object()
    private val sessions = mutableMapOf<String, Session>()
    // Process-local invalidation token. A restart, SIM broadcast or native card command
    // invalidates a cached web snapshot even if the active subscription number is reused.
    private val epochs = mutableMapOf<Int, String>()
    private val recovering = mutableMapOf<String, SwitchRecovery>()

    override fun onCreate(): Boolean {
        val app = requireNotNull(context)
        bridge = TmapiBridge(app)
        subscriptions = app.getSystemService(SubscriptionManager::class.java)
        telephony = app.getSystemService(TelephonyManager::class.java)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                synchronized(gate) {
                    val changed = intent?.getIntExtra("android.telephony.extra.SLOT_INDEX", -1)
                        ?.takeIf { it >= 0 } ?: intent?.getIntExtra("phone", -1) ?: -1
                    if (changed >= 0) epochs.remove(changed) else epochs.clear()
                    // State broadcasts also arrive for the other slot and when
                    // a SIM becomes ready. Only invalidate affected sessions.
                    val invalid = sessions.filterValues { session ->
                        runCatching {
                            val sub = subscriptions.getActiveSubscriptionInfoForSimSlotIndex(session.logicalSlot)
                            sub?.subscriptionId != session.subscription ||
                                telephony.getSimState(session.logicalSlot) in unavailableStates
                        }.getOrDefault(false)
                    }
                    invalid.keys.forEach { runCatching { close(it) } }
                }
            }
        }
        val filter = IntentFilter("android.intent.action.SIM_STATE_CHANGED").apply {
            addAction("android.telephony.action.SIM_CARD_STATE_CHANGED")
            addAction("android.telephony.action.SIM_APPLICATION_STATE_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
        return true
    }

    private fun verifyCaller(): Caller {
        val uid = Binder.getCallingUid()
        if (uid == 0) return Caller.DIAGNOSTIC
        val app = requireNotNull(context)
        val pm = app.packageManager
        fun isPackage(packageName: String) = uid == runCatching { pm.getPackageUid(packageName, 0) }.getOrDefault(-1)
        if (isPackage(CLIENT) && pm.checkSignatures(app.packageName, CLIENT) == PackageManager.SIGNATURE_MATCH) return Caller.COMMLINK
        if (isPackage(NEKOKO) && pm.hasSigningCertificate(NEKOKO, hexToBytes(NEKOKO_CERT), PackageManager.CERT_INPUT_SHA256)) return Caller.NEKOKO
        throw SecurityException("Only signed CommLink and the verified 9eSIM client may access this bridge")
    }

    @Suppress("DEPRECATION")
    private fun connect(slotId: String, requested: List<String>, caller: Caller, provisioning: Boolean, expectedSlot: Int?): LogicalOpenResult {
        // Both clients can open a verification channel immediately after REFRESH. On
        // this modem SELECT can succeed before GetProfilesInfo is usable.
        // Wait before exposing a channel handle to the client.
        if (caller != Caller.DIAGNOSTIC) {
            val recovery = recovering[slotId]?.takeIf {
                SystemClock.elapsedRealtime() - it.startedAt < 45_000L
            }
            if (recovery == null) recovering.remove(slotId)
            if (recovery != null) {
                val deadline = recovery.startedAt + 45_000L
                var stableSub: Int? = null
                var stableSince = 0L
                while (SystemClock.elapsedRealtime() < deadline && recovering[slotId] == recovery) {
                    val now = SystemClock.elapsedRealtime()
                    val sub = subscriptions.getActiveSubscriptionInfoForSimSlotIndex(recovery.logicalSlot)?.subscriptionId
                    val ready = sub != null && telephony.getSimState(recovery.logicalSlot) == TelephonyManager.SIM_STATE_READY
                    if (!ready || sub != stableSub) {
                        stableSub = if (ready) sub else null
                        stableSince = now
                    }
                    if (ready && now - recovery.startedAt >= 15_000L && now - stableSince >= 3_000L) {
                        val opened = runCatching { open(slotId, requested, caller, provisioning, expectedSlot) }.getOrNull()
                        if (opened != null) {
                            val usable = runCatching { probeProfiles(opened.connectionId, caller) }.getOrDefault(false)
                            if (usable) {
                                recovering.remove(slotId)
                                return opened
                            }
                            runCatching { close(opened.connectionId) }
                        }
                    }
                    // Release the provider lock while the modem settles.
                    gate.wait(1_000L)
                }
                if (recovering[slotId] == recovery) {
                    recovering.remove(slotId)
                    error("SIM is still reloading; reopen the reader")
                }
            }
        }
        return open(slotId, requested, caller, provisioning, expectedSlot)
    }

    @Suppress("DEPRECATION")
    private fun open(slotId: String, requested: List<String>, caller: Caller, provisioning: Boolean, expectedSlot: Int?): LogicalOpenResult {
        val slot = bridge.listSlots().single { it.id == slotId && it.present }
        val logical = requireNotNull(slot.logicalSlotIndex)
        check(expectedSlot == null || logical == expectedSlot) { "Slot mapping changed" }
        val sub = requireNotNull(subscriptions.getActiveSubscriptionInfoForSimSlotIndex(logical)) { "No active subscription in this slot" }
        check(sessions.values.none { it.logicalSlot == logical && it.caller != caller }) { "Another manager is using this card" }
        val manager = telephony.createForSubscriptionId(sub.subscriptionId)
        val candidates = if (caller == Caller.NEKOKO) requested.map { it.uppercase() }.filter { it in AIDS } else AIDS
        require(candidates.isNotEmpty())
        var reason = "No compatible eSIM application"
        // Some rooted Android telephony implementations accept the same AID only in its lowercase hex representation.
        val variants = candidates.distinct().flatMap { if (it == AIDS.first()) listOf(it, it.lowercase()) else listOf(it) }
        var absent = 0
        for (aid in variants) {
            val response = try { manager.iccOpenLogicalChannel(aid, 0) }
            catch (e: Exception) { reason = e.message ?: e.javaClass.simpleName; continue }
            if (response.status == IccOpenLogicalChannelResponse.STATUS_NO_ERROR) {
                val id = "sub:${UUID.randomUUID()}"
                sessions[id] = Session(caller, slotId, logical, sub.subscriptionId, manager, response.channel, provisioning)
                return LogicalOpenResult(id, aid.uppercase(), response.selectResponse?.toHex(), response.channel)
            }
            if (response.status == IccOpenLogicalChannelResponse.STATUS_NO_SUCH_ELEMENT) absent++
            reason = "Subscription channel status ${response.status}"
        }
        if (absent == variants.size) throw NoManagementApp()
        error(reason)
    }

    @Suppress("DEPRECATION")
    private fun close(id: String) {
        val session = sessions.remove(id) ?: return
        if (subscriptions.getActiveSubscriptionInfoForSimSlotIndex(session.logicalSlot)?.subscriptionId == session.subscription) {
            session.manager.iccCloseLogicalChannel(session.channel)
        }
    }

    @Suppress("DEPRECATION")
    private fun transmit(id: String, apdu: String, caller: Caller): String {
        val session = requireNotNull(sessions[id])
        check(session.caller == caller)
        check(subscriptions.getActiveSubscriptionInfoForSimSlotIndex(session.logicalSlot)?.subscriptionId == session.subscription) { "Subscription changed" }
        val command = parseApdu(apdu)
        if (caller == Caller.NEKOKO && command.ins == 0xE2) epochs.remove(session.logicalSlot)
        // Track only complete enable/disable commands. Never automatically
        // resend a management write, even if its response was lost.
        if (caller != Caller.DIAGNOSTIC && isProfileSwitch(command)) {
            recovering[session.slotId] = SwitchRecovery(session.logicalSlot, SystemClock.elapsedRealtime())
        }
        return requireNotNull(session.manager.iccTransmitApduLogicalChannel(session.channel, command.cla, command.ins, command.p1, command.p2, command.p3, command.data))
    }

    private fun probeProfiles(id: String, caller: Caller): Boolean {
        // Only a real read can prove the card is ready. Drain GET RESPONSE
        // fragments before handing the same fresh channel to the app.
        var response = transmit(id, "80E291000CBF2D095C075A9F7090919295", caller)
        repeat(32) {
            val sw = response.takeLast(4).uppercase()
            if (sw == "9000") return true
            if (!sw.startsWith("61") || sw.length != 4) return false
            response = transmit(id, "80C00000" + sw.takeLast(2), caller)
        }
        return false
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val caller = verifyCaller()
        val diagnostic = caller == Caller.DIAGNOSTIC
        val identity = Binder.clearCallingIdentity()
        try {
            val input = extras ?: Bundle.EMPTY
            fun value(key: String) = requireNotNull(input.getString(key)).let { if (diagnostic) Uri.decode(it) else it }
            val result = Bundle().apply { putBoolean("ok", true) }
            synchronized(gate) { when (method) {
                "listSlots" -> result.putParcelableArrayList("slots", ArrayList(bridge.listSlots().map { it.toBundle() }))
                "capabilities" -> {
                    check(caller == Caller.COMMLINK)
                    result.putBoolean("provisioning", true)
                }
                "deviceTac" -> {
                    check(caller == Caller.COMMLINK)
                    val slot = input.getInt("logicalSlot", -1)
                    require(slot in 0..1 && Build.VERSION.SDK_INT >= 29)
                    result.putString("tac", telephony.getTypeAllocationCode(slot))
                }
                // Lightweight, authorized status: no logical channel or profile command.
                "slotStatus" -> {
                    check(caller == Caller.COMMLINK)
                    val slot = input.getInt("logicalSlot", -1)
                    require(slot in 0..1)
                    result.putString("epoch", epochs.getOrPut(slot) { UUID.randomUUID().toString() })
                    val sim = telephony.getSimState(slot)
                    val sub = subscriptions.getActiveSubscriptionInfoForSimSlotIndex(slot)
                    val busy = sessions.values.any { it.logicalSlot == slot && it.caller != caller }
                    result.putString("presence", when {
                        sim == TelephonyManager.SIM_STATE_ABSENT -> "absent"
                        sim in unavailableStates && sim != TelephonyManager.SIM_STATE_NOT_READY -> "fault"
                        sim == TelephonyManager.SIM_STATE_PIN_REQUIRED || sim == TelephonyManager.SIM_STATE_PUK_REQUIRED ||
                            sim == TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "locked"
                        sub == null || sim != TelephonyManager.SIM_STATE_READY -> "loading"
                        busy -> "occupied"
                        else -> "present"
                    })
                    if (sub != null && sim == TelephonyManager.SIM_STATE_READY) {
                        val service = runCatching { telephony.createForSubscriptionId(sub.subscriptionId).serviceState }.getOrNull()
                        // A profile can change between the two Android queries.
                        val after = subscriptions.getActiveSubscriptionInfoForSimSlotIndex(slot)
                        if (after?.subscriptionId == sub.subscriptionId && after.iccId == sub.iccId) {
                            result.putString("iccid", sub.iccId)
                            result.putInt("service", service?.state ?: -1)
                            result.putBoolean("roaming", service?.roaming == true)
                        } else result.putString("presence", "loading")
                    }
                }
                "lineInfo" -> {
                    check(caller == Caller.COMMLINK)
                    val slot = input.getInt("logicalSlot", -1)
                    require(slot in 0..1)
                    val sub = requireNotNull(subscriptions.getActiveSubscriptionInfoForSimSlotIndex(slot))
                    val number = if (Build.VERSION.SDK_INT >= 33) runCatching { subscriptions.getPhoneNumber(sub.subscriptionId) }.getOrNull() else null
                    result.putString("iccid", sub.iccId)
                    result.putString("number", number?.takeIf { it.isNotBlank() } ?: sub.number)
                    result.putString("region", telephony.createForSubscriptionId(sub.subscriptionId).simCountryIso)
                }
                "connectLogicalChannel" -> {
                    val slot = value("slotId")
                    require(slot.matches(Regex("tmapi:slot:[0-9]+:port:[0-9]+")))
                    val aids = input.getStringArrayList("aids") ?: arrayListOf(requireNotNull(arg))
                    require(aids.isNotEmpty() && aids.all { it.uppercase() in AIDS })
                    val expected = if (caller == Caller.COMMLINK && input.containsKey("logicalSlot"))
                        input.getInt("logicalSlot").also { require(it in 0..1) } else null
                    val connection = connect(slot, aids, caller, caller == Caller.COMMLINK && input.getBoolean("provisioning"), expected)
                    result.putString("connectionId", connection.connectionId)
                    result.putString("selectedAid", connection.selectedAid)
                    result.putInt("channelNumber", connection.channelNumber)
                    result.putString("selectResponse", connection.selectResponse)
                }
                "transmitLogical" -> {
                    val connection = value("connectionId")
                    val apdu = value("apdu").uppercase()
                    val read = apdu in READ_COMMANDS || apdu.matches(Regex("80C00000[0-9A-F]{2}"))
                    val enable = apdu.matches(Regex("80E2910014BF3111A00C5A0A[0-9A-F]{20}8101FF"))
                    val provisioning = caller == Caller.COMMLINK && sessions[connection]?.provisioning == true &&
                        apdu.matches(Regex("80E2(11|91)[0-9A-F]{4}(?:[0-9A-F]{2}){1,255}")) &&
                        apdu.substring(8, 10).toInt(16) == (apdu.length - 10) / 2
                    require(read || (enable && caller == Caller.COMMLINK) || provisioning ||
                        (caller == Caller.NEKOKO && apdu.length in 8..522 && apdu.matches(Regex("[0-9A-F]+")))) { "Unsupported card operation" }
                    result.putString("responseApdu", transmit(connection, apdu, caller))
                }
                "closeLogicalChannel" -> {
                    val id = value("connectionId")
                    if (sessions[id]?.caller == caller) close(id)
                }
                else -> error("Unsupported operation")
            } }
            return result
        } catch (e: Exception) {
            return Bundle().apply {
                putBoolean("ok", false)
                putString("errorCode", if (caller == Caller.COMMLINK && e is NoManagementApp) "NO_MANAGEMENT_APP" else "ERROR")
                putString("errorMessage", if (diagnostic) (e.message ?: e.javaClass.simpleName).take(160) else "Card operation failed")
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val CLIENT = "me.capcom.smsgateway.iphone"
        private const val NEKOKO = "ee.nekoko.nlpa.flavor1"
        private const val NEKOKO_CERT = "6966004ad0161165335f9204f8f5a52df49fe068c9545c0c589c23221af8d3a4"
        private val unavailableStates = setOf(TelephonyManager.SIM_STATE_ABSENT, TelephonyManager.SIM_STATE_NOT_READY,
            TelephonyManager.SIM_STATE_CARD_IO_ERROR, TelephonyManager.SIM_STATE_PERM_DISABLED)
        internal fun isProfileSwitch(command: ParsedApdu): Boolean =
            command.ins == 0xE2 && command.p1 == 0x91 && command.p2 == 0 &&
                command.data?.matches(Regex("(?i)BF3[12]11A00C5A0A[0-9A-F]{20}8101[0-9A-F]{2}")) == true
        // Documented ISD-R identifiers in the NekokoLPA project, tried in order.
        private val AIDS = listOf("A0000005591010FFFFFFFF8900000100", "A0000005591010FFFFFFFF8900050500", "A0000005591010000000008900000300", "A0000005591010FFFFFFFF8900000177")
        private val READ_COMMANDS = setOf("80E2910006BF3E035C015A", "80E291000CBF2D095C075A9F7090919295")
    }
}

