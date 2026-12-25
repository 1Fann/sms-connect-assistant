package me.capcom.smsgateway.modules.iphone

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import me.capcom.smsgateway.modules.directory.DirectoryProvider
import me.capcom.smsgateway.modules.voice.VoiceGatewayProbe
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.os.Build
import me.capcom.smsgateway.helpers.SubscriptionsHelper
import org.json.JSONObject
import java.util.UUID

/** Each device owns stable card slots. Android subscription IDs describe the SIM currently in them. */
internal class DeviceRegistry(private val ctx: Context,
    private val allowed:(String)->Boolean={ContextCompat.checkSelfPermission(ctx,it)==PackageManager.PERMISSION_GRANTED},
    private val localSlots:()->Map<Int,Int> = { SubscriptionsHelper.activeSubscriptionIdsBySlot(ctx) }
) {
    private data class Presence(val elapsed: Long, val wallTime: Long)
    private val heartbeats = mutableMapOf<String, Presence>()
    private val legacyLabels = PhoneLabels(ctx)
    private var localSnapshot: Map<Int,Int>? = null

    fun setSlotTakeover(db:SQLiteDatabase,device:String,slot:Int,lineId:String,enabled:Boolean) {
        val key="takeover:$device:$slot"
        if(!enabled){db.execSQL("DELETE FROM line_preferences WHERE name=?",arrayOf(key));return}
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO line_preferences(name,line_id) VALUES(?,?)",arrayOf(key,lineId))
            db.execSQL("UPDATE lines SET confirmed=1 WHERE line_id=? AND sub>=0",arrayOf(lineId))
            db.setTransactionSuccessful()
        } finally {db.endTransaction()}
    }


    fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE devices(device TEXT PRIMARY KEY,auth TEXT UNIQUE,label TEXT NOT NULL,model TEXT NOT NULL DEFAULT '',os TEXT NOT NULL DEFAULT '',last_seen INTEGER NOT NULL DEFAULT 0,protocol INTEGER NOT NULL DEFAULT 1,sms_read INTEGER NOT NULL DEFAULT 1,sms_send INTEGER NOT NULL DEFAULT 1,contacts_read INTEGER NOT NULL DEFAULT 0,contacts_write INTEGER NOT NULL DEFAULT 0,calls_read INTEGER NOT NULL DEFAULT 0,voice_version TEXT NOT NULL DEFAULT '',push_after INTEGER NOT NULL,revoked INTEGER NOT NULL DEFAULT 0)")
        createLineTables(db)
        db.execSQL("CREATE TABLE line_preferences(name TEXT PRIMARY KEY,line_id TEXT NOT NULL)")
        db.execSQL("CREATE TABLE sms_bindings(request_id TEXT PRIMARY KEY,slot INTEGER NOT NULL,sub INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE invitations(code_hash TEXT PRIMARY KEY,expires INTEGER NOT NULL,pending_auth TEXT,model TEXT,restore_device TEXT)")
        db.execSQL("CREATE TABLE retired_tokens(digest TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE client_receipts(scope TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(scope,id))")
        db.execSQL("INSERT INTO devices(device,label,model,os,protocol,push_after) VALUES('server',?,?,?,3,0)",
            arrayOf(legacyLabels.phoneName("server"),Build.MODEL,Build.VERSION.RELEASE))
        val prefs = ctx.getSharedPreferences("peer-hub",0)
        val digest = prefs.getString("auth",null)
        if (digest != null) {
            db.execSQL("INSERT INTO devices(device,auth,label,protocol,push_after) VALUES('peer',?,?,2,?)",
                arrayOf(digest,legacyLabels.phoneName("peer"),prefs.getLong("push-after",System.currentTimeMillis())))
            observe(db,"peer",slotMap(JSONObject(prefs.getString("slots","{}")!!)))
        }
        val invite = prefs.getString("invite",null)
        if (invite != null) db.execSQL("INSERT INTO invitations(code_hash,expires) VALUES(?,?)",arrayOf(invite,prefs.getLong("expiry",0)))
    }

    private fun createLineTables(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE lines(line_id TEXT PRIMARY KEY,alias INTEGER NOT NULL UNIQUE,device TEXT NOT NULL,slot INTEGER NOT NULL,sub INTEGER NOT NULL,name TEXT NOT NULL,present INTEGER NOT NULL,confirmed INTEGER NOT NULL,enabled INTEGER NOT NULL DEFAULT 1,sort_order INTEGER NOT NULL DEFAULT 0,UNIQUE(device,slot))")
        db.execSQL("CREATE TABLE sim_history(device TEXT NOT NULL,slot INTEGER NOT NULL,sub INTEGER NOT NULL,legacy_alias INTEGER UNIQUE,phone_name TEXT NOT NULL,sim_name TEXT NOT NULL,PRIMARY KEY(device,slot,sub))")
        db.execSQL("CREATE INDEX sim_history_subscription ON sim_history(device,sub)")
    }

    fun migrateSlots(db:SQLiteDatabase) {
        db.execSQL("ALTER TABLE lines RENAME TO subscription_lines")
        createLineTables(db)
        db.execSQL("""
            INSERT INTO sim_history(device,slot,sub,legacy_alias,phone_name,sim_name)
            SELECT l.device,l.slot,l.sub,l.alias,d.label,l.name
            FROM subscription_lines l JOIN devices d ON d.device=l.device
        """.trimIndent())
        // Keep the live row's existing identity and settings. For an empty slot,
        // prefer its saved takeover target, then its default, then the latest row.
        db.execSQL("""
            INSERT INTO lines
            SELECT l.* FROM subscription_lines l
            WHERE l.line_id=(
                SELECT c.line_id FROM subscription_lines c
                WHERE c.device=l.device AND c.slot=l.slot
                ORDER BY c.present DESC,
                    EXISTS(SELECT 1 FROM line_preferences p WHERE p.name='takeover:' || c.device || ':' || c.slot AND p.line_id=c.line_id) DESC,
                    EXISTS(SELECT 1 FROM line_preferences p WHERE p.name='default' AND p.line_id=c.line_id) DESC,
                    c.rowid DESC LIMIT 1
            )
        """.trimIndent())
        db.execSQL("""
            UPDATE line_preferences SET line_id=(
                SELECT l.line_id FROM subscription_lines old JOIN lines l ON l.device=old.device AND l.slot=old.slot
                WHERE old.line_id=line_preferences.line_id
            )
            WHERE name='default' AND line_id IN (SELECT line_id FROM subscription_lines)
        """.trimIndent())
        db.execSQL("""
            UPDATE line_preferences SET line_id=(
                SELECT l.line_id FROM lines l WHERE line_preferences.name='takeover:' || l.device || ':' || l.slot
            )
            WHERE name IN (SELECT 'takeover:' || device || ':' || slot FROM lines)
        """.trimIndent())
        db.execSQL("DROP TABLE subscription_lines")
        val incomplete=db.rawQuery("""
            SELECT d.device FROM devices d
            WHERE (SELECT COUNT(*) FROM lines l WHERE l.device=d.device AND l.slot IN (1,2))<2
        """.trimIndent(),null).use { c -> buildList { while(c.moveToNext())add(c.getString(0)) } }
        for(device in incomplete) {
            val present=db.rawQuery("SELECT slot,sub FROM lines WHERE device=? AND present=1",arrayOf(device))
                .use { c -> buildMap { while(c.moveToNext())put(c.getInt(0),c.getInt(1)) } }
            observe(db,device,present)
        }
    }

    fun refreshLocal(db:SQLiteDatabase) {
        val slots = localSlots()
        if (localSnapshot == slots) return
        db.beginTransaction()
        try {
            observe(db,"server",slots)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        localSnapshot=slots
    }

    fun observe(db: SQLiteDatabase,device:String,slots:Map<Int,Int>) {
        data class Binding(val sub:Int,val present:Boolean)
        val prior=db.rawQuery("SELECT slot,sub,present FROM lines WHERE device=?",arrayOf(device)).use { cursor ->
            buildMap { while(cursor.moveToNext())put(cursor.getInt(0),Binding(cursor.getInt(1),cursor.getInt(2)!=0)) }
        }
        for(slot in (prior.keys+slots.keys+listOf(1,2)).sorted()) {
            val previous=prior[slot]
            val incoming=slots[slot]
            if(previous==null) {
                val legacyAlias=when {
                    device=="server" && slot in 1..4 -> slot
                    device=="peer" && slot in 1..4 -> slot+100
                    else -> null
                }
                val freeLegacy=legacyAlias?.takeUnless { candidate ->
                    db.rawQuery("SELECT 1 FROM lines WHERE alias=? UNION ALL SELECT 1 FROM sim_history WHERE legacy_alias=? LIMIT 1",
                        arrayOf(candidate.toString(),candidate.toString())).use { it.moveToFirst() }
                }
                val alias=freeLegacy ?: db.rawQuery(
                    "SELECT max(9999,coalesce(max(alias),0))+1 FROM (SELECT alias FROM lines UNION ALL SELECT legacy_alias FROM sim_history)",null
                ).use { it.moveToFirst();it.getInt(0) }
                val name=if(legacyAlias!=null)legacyLabels.simName(alias) else "卡 $slot"
                db.execSQL("INSERT INTO lines(line_id,alias,device,slot,sub,name,present,confirmed) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(UUID.randomUUID().toString(),alias,device,slot,incoming?:-1,name,if(incoming==null)0 else 1,if(incoming==null)0 else 1))
            } else if(incoming==null) {
                if(previous.present)db.execSQL("UPDATE lines SET present=0 WHERE device=? AND slot=?",arrayOf(device,slot))
                if(previous.sub in slots.values && previous.present)db.execSQL("UPDATE lines SET confirmed=0 WHERE device=? AND slot=? AND confirmed=1",arrayOf(device,slot))
            } else if(previous.sub==incoming) {
                if(!previous.present)db.execSQL("UPDATE lines SET present=1,confirmed=CASE WHEN EXISTS(SELECT 1 FROM line_preferences WHERE name=?) THEN 1 ELSE confirmed END WHERE device=? AND slot=?",
                    arrayOf("takeover:$device:$slot",device,slot))
            } else {
                db.execSQL("""
                    INSERT OR IGNORE INTO sim_history(device,slot,sub,phone_name,sim_name)
                    SELECT l.device,l.slot,l.sub,d.label,l.name FROM lines l JOIN devices d ON l.device=d.device
                    WHERE l.device=? AND l.slot=? AND l.sub>=0
                """.trimIndent(),arrayOf(device,slot))
                db.execSQL("UPDATE lines SET sub=?,present=1,confirmed=CASE WHEN sub<0 OR EXISTS(SELECT 1 FROM line_preferences WHERE name=?) THEN 1 ELSE 0 END WHERE device=? AND slot=?",
                    arrayOf(incoming,"takeover:$device:$slot",device,slot))
            }
        }
    }

    fun seen(device: String, wallTime: Long) {
        heartbeats[device] = Presence(SystemClock.elapsedRealtime(), wallTime)
    }
    fun offline(device:String) { heartbeats.remove(device) }
    fun online(device:String):Boolean = device=="server" || heartbeats[device]?.let { SystemClock.elapsedRealtime()-it.elapsed in 0..15000 } == true

    fun devices(db:SQLiteDatabase):List<Map<String,Any>> = db.rawQuery("SELECT device,label,model,os,last_seen,protocol,sms_read,sms_send,contacts_read,contacts_write,calls_read,voice_version FROM devices WHERE revoked=0 ORDER BY rowid",null).use{ c->
        buildList { while(c.moveToNext()) {
            val id=c.getString(0)
            val features=listOf("sms.read","sms.send","contacts.read","contacts.write","calls.read")
            val capabilities=if(id=="server"){
                val directory=DirectoryProvider(ctx)
                features.filter{ when(it){
                    "sms.read"->allowed(Manifest.permission.READ_SMS)
                    "sms.send"->allowed(Manifest.permission.SEND_SMS)
                    else->directory.allowed(it)
                }}
            }else features.filterIndexed { index,_-> c.getInt(index+6)!=0 }
            val version=if(id=="server")runCatching{VoiceGatewayProbe.detect(ctx)["version"] as? String}.getOrNull().orEmpty() else c.getString(11)
            add(mapOf("id" to id,"deviceId" to id,"name" to c.getString(1),"model" to c.getString(2),"androidVersion" to c.getString(3),
                "voiceAgentVersion" to version,"lastSeen" to (if(id=="server") System.currentTimeMillis() else heartbeats[id]?.wallTime ?: c.getLong(4)),"protocol" to c.getInt(5),"online" to online(id),
                "role" to if(id=="server")"server" else "peer","capabilities" to capabilities))
        }}
    }

    fun lines(db:SQLiteDatabase):List<Map<String,Any>> = db.rawQuery(
        "SELECT l.alias,l.line_id,l.device,d.label,l.slot,l.sub,l.name,l.present,l.confirmed,d.sms_send,l.enabled,l.sort_order,EXISTS(SELECT 1 FROM line_preferences p WHERE p.name='default' AND p.line_id=l.line_id),EXISTS(SELECT 1 FROM line_preferences p WHERE p.name='takeover:' || l.device || ':' || l.slot) FROM lines l JOIN devices d ON d.device=l.device WHERE d.revoked=0 ORDER BY l.sort_order,d.rowid,l.slot,l.alias",null
    ).use{ c-> buildList {while(c.moveToNext()){
        val device=c.getString(2)
        val confirmed=c.getInt(8)!=0
        val enabled=c.getInt(10)!=0
        val lineOnline=online(device)&&c.getInt(7)!=0&&confirmed&&enabled
        val available=lineOnline&& (if(device=="server")allowed(Manifest.permission.SEND_SMS) else c.getInt(9)!=0)
        val name=c.getString(3)+" · "+c.getString(6)
        add(mapOf("id" to c.getInt(0),"lineId" to c.getString(1),"phoneId" to device,"deviceId" to device,"phoneName" to c.getString(3),
            "slot" to c.getInt(4),"subscriptionId" to c.getInt(5),"simName" to c.getString(6),"name" to name,
            "deviceOnline" to online(device),"lineOnline" to lineOnline,"enabled" to enabled,"sortOrder" to c.getInt(11),"isDefault" to (c.getInt(12)!=0),
            "slotBound" to true,"simBinding" to PrivateStore.hash(c.getString(1)+":"+c.getInt(5)),"followSlot" to (c.getInt(13)!=0),"confirmed" to confirmed,"present" to (c.getInt(7)!=0),"online" to available,"smsAvailable" to available,"voiceAvailable" to false))
    }} }

    companion object {
        fun slotMap(slots:JSONObject):Map<Int,Int> {
            // This is a wire-resource ceiling for one radio's heartbeat, not a limit on registered devices.
            require(slots.length()<=256) { "单次 SIM 心跳超过上限" }
            val result = slots.keys().asSequence().associate { key ->
                val slot=key.toInt()
                val sub=slots.opt(key)?.toString()?.toIntOrNull()
                require(slot in 1..65535 && sub!=null && sub>=0 && key==slot.toString())
                slot to sub
            }
            require(result.values.distinct().size == result.size)
            return result
        }
    }
}
