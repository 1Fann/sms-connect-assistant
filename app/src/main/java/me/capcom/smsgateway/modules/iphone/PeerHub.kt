package me.capcom.smsgateway.modules.iphone

import android.content.Context
import android.database.DatabaseUtils
import me.capcom.smsgateway.modules.directory.DirectoryService
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One database owns each peer credential, its histories, notifications, SIMs and jobs. */
class PeerHub internal constructor(val ctx: Context, databaseName:String="paired-phone.db",
    private val registry:DeviceRegistry=DeviceRegistry(ctx),
    private val directory:()->DirectoryService={DirectoryService.get(ctx)}
): SQLiteOpenHelper(ctx,databaseName,null,4) {
    private val gson=Gson()
    private val peerWaits = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val pushReady = Channel<Unit>(Channel.CONFLATED)
    val paired get()=devices().any { it["id"]!="server" }

    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY, row TEXT NOT NULL)")
        db.execSQL("CREATE TABLE sends(id TEXT PRIMARY KEY, row TEXT NOT NULL, sub INTEGER NOT NULL, phase TEXT NOT NULL, checked INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE push_events(id TEXT PRIMARY KEY,address TEXT NOT NULL)")
        upgradeRegistry(db)
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int) {
        if(old<2) {
            db.execSQL("ALTER TABLE sends ADD COLUMN checked INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE TABLE push_events(id TEXT PRIMARY KEY,address TEXT NOT NULL)")
            db.rawQuery("SELECT id,row FROM sends WHERE phase='done'",null).use { c->while(c.moveToNext()) {
                if(gson.fromJson(c.getString(1),SmsRow::class.java).state=="sent")db.execSQL("UPDATE sends SET phase='sent' WHERE id=?",arrayOf(c.getString(0)))
            } }
        }
        if(old<3) upgradeRegistry(db)
        else if(old<4) registry.migrateSlots(db)
    }

    // SQLiteOpenHelper runs schema migration and user_version change in one transaction.
    private fun upgradeRegistry(db:SQLiteDatabase) {
        registry.create(db)
        db.execSQL("ALTER TABLE history RENAME TO history_v2")
        db.execSQL("CREATE TABLE history(seq INTEGER PRIMARY KEY AUTOINCREMENT,device TEXT NOT NULL,source_id INTEGER NOT NULL,row TEXT NOT NULL,UNIQUE(device,source_id))")
        db.execSQL("INSERT INTO history(seq,device,source_id,row) SELECT id,'peer',id,row FROM history_v2")
        db.execSQL("DROP TABLE history_v2")
        db.execSQL("ALTER TABLE sends ADD COLUMN device TEXT NOT NULL DEFAULT 'peer'")
        db.execSQL("ALTER TABLE sends ADD COLUMN slot INTEGER")
        db.execSQL("ALTER TABLE history ADD COLUMN address TEXT")
        db.execSQL("ALTER TABLE sends ADD COLUMN address TEXT")
        for(table in listOf("history","sends")) {
            db.rawQuery("SELECT rowid,row FROM "+table,null).use { c-> while(c.moveToNext()){
                val row=gson.fromJson(c.getString(1),SmsRow::class.java)
                db.execSQL("UPDATE "+table+" SET address=? WHERE rowid=?",arrayOf(row.address,c.getLong(0)))
            } }
        }
        db.execSQL("CREATE INDEX history_owner_address ON history(device,address)")
        db.execSQL("CREATE INDEX sends_owner_address ON sends(device,address)")
        db.execSQL("CREATE INDEX job_owner ON sends(device,phase,checked)")
        db.execSQL("ALTER TABLE push_events RENAME TO push_events_v2")
        db.execSQL("CREATE TABLE push_events(device TEXT NOT NULL,id TEXT NOT NULL,address TEXT NOT NULL,PRIMARY KEY(device,id))")
        db.execSQL("INSERT INTO push_events(device,id,address) SELECT 'peer',id,address FROM push_events_v2")
        db.execSQL("DROP TABLE push_events_v2")
    }

    private fun scalar(sql:String,vararg args:String):String? =
        readableDatabase.rawQuery(sql,args).use { if(it.moveToFirst()) it.getString(0) else null }

    @Synchronized fun invite():String {
        val code=PrivateStore.token().take(20)
        writableDatabase.execSQL("DELETE FROM invitations")
        writableDatabase.execSQL("INSERT INTO invitations(code_hash,expires) VALUES(?,?)",arrayOf(PrivateStore.hash(code),System.currentTimeMillis()+180000))
        return code
    }

    @Synchronized fun deviceForToken(token:String):String? {
        if(!token.matches(Regex("[a-f0-9]{64}")))return null
        return scalar("SELECT device FROM devices WHERE auth=? AND revoked=0",PrivateStore.hash(token))
    }
    fun authorized(token:String)=deviceForToken(token)!=null

    @Synchronized fun pair(code:String,token:String):Boolean = requestLink(code,token,"")=="ok"
    @Synchronized fun requestLink(code:String,token:String,model:String,previousToken:String?=null):String {
        if(!token.matches(Regex("[a-f0-9]{64}")))return "forbidden"
        if(authorized(token)) return "ok"
        if(!code.matches(Regex("[a-f0-9]{20}")))return "forbidden"
        val digest=PrivateStore.hash(token)
        if (scalar("SELECT digest FROM retired_tokens WHERE digest=?",digest)!=null) return "forbidden"
        val restoreDevice=previousToken?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }?.let {
            scalar("SELECT device FROM devices WHERE auth=? AND revoked=1",PrivateStore.hash(it))
        }
        val codeHash=PrivateStore.hash(code)
        val db=writableDatabase
        db.beginTransaction()
        try {
            val valid=db.rawQuery("SELECT pending_auth FROM invitations WHERE code_hash=? AND expires>?",arrayOf(codeHash,System.currentTimeMillis().toString())).use{ c->
                c.moveToFirst() && (c.isNull(0) || c.getString(0)==digest)
            }
            if(!valid) return "forbidden"
            db.execSQL("UPDATE invitations SET pending_auth=?,model=?,restore_device=? WHERE code_hash=?",arrayOf(digest,model.take(80),restoreDevice,codeHash))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return "pending"
    }

    @Synchronized fun pending():Pair<String,String>?=readableDatabase.rawQuery(
        "SELECT pending_auth,model FROM invitations WHERE pending_auth IS NOT NULL AND expires>?",arrayOf(System.currentTimeMillis().toString())
    ).use { if(it.moveToFirst()) it.getString(0) to it.getString(1) else null }

    @Synchronized fun approve(digest:String) {
        val request=pending() ?: return
        require(request.first==digest)
        val db=writableDatabase
        db.beginTransaction()
        try { enroll(db,digest,request.second);db.setTransactionSuccessful() }
        finally {db.endTransaction()}
    }
    private fun enroll(db:SQLiteDatabase,digest:String,model:String) {
        val known=scalar("SELECT restore_device FROM invitations WHERE pending_auth=?",digest)
        if(known!=null) {
            db.execSQL("UPDATE devices SET revoked=0,auth=?,push_after=? WHERE device=? AND revoked=1",arrayOf(digest,System.currentTimeMillis(),known))
        } else {
            val id=UUID.randomUUID().toString()
            db.execSQL("INSERT INTO devices(device,auth,label,model,push_after) VALUES(?,?,?,?,?)",arrayOf(id,digest,model.ifBlank{"共享手机"},model,System.currentTimeMillis()))
            registry.observe(db,id,emptyMap())
        }
        db.execSQL("DELETE FROM invitations WHERE pending_auth=?",arrayOf(digest))
    }

    @Synchronized fun revoke(id:String) {
        require(id!="server")
        val db=writableDatabase
        db.beginTransaction()
        try{
            db.execSQL("INSERT OR IGNORE INTO retired_tokens SELECT auth FROM devices WHERE device=? AND auth IS NOT NULL",arrayOf(id))
            db.execSQL("UPDATE devices SET revoked=1 WHERE device=?",arrayOf(id))
            db.execSQL("DELETE FROM push_events WHERE device=?",arrayOf(id))
            db.execSQL("DELETE FROM invitations")
            db.setTransactionSuccessful()
        } finally {db.endTransaction()}
        registry.offline(id)
        directory().revoke(id)
        wakePeer(id)
    }

    @Synchronized fun devices()=registry.devices(readableDatabase)
    @Synchronized fun allLines():List<Map<String,Any>> {
        registry.refreshLocal(writableDatabase)
        return registry.lines(readableDatabase).also { me.capcom.smsgateway.modules.voice.IncomingLineNames.publish(ctx,it) }
    }
    fun lines()=allLines().filter{it["deviceId"]!="server"}
    fun line(id:String)=allLines().firstOrNull{it["lineId"]==id}
    private data class SmsLine(val alias:Int?,val label:String)

    private fun subscriptionLines(device:String):Map<Int,SmsLine> = readableDatabase.rawQuery("""
        SELECT h.sub,NULL,h.phone_name || ' · ' || h.sim_name FROM sim_history h WHERE h.device=?
        UNION ALL
        SELECT l.sub,CASE WHEN l.present=1 THEN l.alias END,d.label || ' · ' || l.name
        FROM lines l JOIN devices d ON d.device=l.device WHERE l.device=? AND l.sub>=0
        ORDER BY 2
    """.trimIndent(),arrayOf(device,device)).use { c ->
        buildMap {
            while(c.moveToNext())put(c.getInt(0),SmsLine(if(c.isNull(1))null else c.getInt(1),c.getString(2)))
        }
    }

    fun localHistory(row:SmsRow):SmsRow = localHistory(listOf(row)).single()
    fun localHistory(rows:List<SmsRow>):List<SmsRow> {
        if(rows.isEmpty())return rows
        val bindings=subscriptionLines("server")
        return rows.map { row ->
            val line=bindings[row.sourceSubscription]
            row.copy(sim=if(line!=null)line.alias else row.sim,sourceSubscription=null,lineLabel=line?.label)
        }
    }

    fun localSendLine(requestId:String,oldSlot:Int?):Pair<Int?,String?> =
        readableDatabase.rawQuery("""
            SELECT CASE WHEN l.sub=b.sub AND l.present=1 THEN l.alias END,
                CASE WHEN l.sub=b.sub THEN d.label || ' · ' || l.name
                     ELSE h.phone_name || ' · ' || h.sim_name END
            FROM sms_bindings b
            LEFT JOIN lines l ON l.device='server' AND l.slot=b.slot
            LEFT JOIN devices d ON d.device=l.device
            LEFT JOIN sim_history h ON h.device='server' AND h.slot=b.slot AND h.sub=b.sub
            WHERE b.request_id=?
        """.trimIndent(),arrayOf(requestId)).use { c ->
            if(c.moveToFirst())(if(c.isNull(0))null else c.getInt(0)) to c.getString(1) else oldSlot to null
        }

    @Synchronized fun isRemote(alias:Int)=scalar("SELECT device FROM lines WHERE alias=?",alias.toString())?.let{it!="server"} ?: (alias in 101..104)
    @Synchronized fun deviceOfAlias(alias:Int):String? {
        if(alias in 1..4)registry.refreshLocal(writableDatabase)
        return scalar("SELECT device FROM lines WHERE alias=?",alias.toString())
    }

    fun clientReceipt(scope:String,id:String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO client_receipts(scope,id) VALUES(?,?)",arrayOf(scope,id))
    }
    fun clientReceipts(scope:String):List<String> =
        readableDatabase.rawQuery("SELECT id FROM client_receipts WHERE scope=? ORDER BY rowid LIMIT 100",arrayOf(scope)).use { c->
            buildList { while(c.moveToNext()) add(c.getString(0)) }
        }
    fun confirmClientReceipts(scope:String,ids:List<String>) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.delete("client_receipts","scope=? AND id=?",arrayOf(scope,it)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun checkedName(name:String)=name.trim().also { require(it.length<=30 && it.none(Char::isISOControl)) }
    @Synchronized fun renameDevice(id:String,name:String) {
        val label=checkedName(name)
        require(devices().any{it["id"]==id})
        writableDatabase.execSQL("UPDATE devices SET label=? WHERE device=?",arrayOf(label.ifEmpty{if(id=="server")"服务器手机" else "共享手机"},id))
        allLines()
    }
    @Synchronized fun renameLine(alias:Int,name:String) {
        val label=checkedName(name)
        val line=allLines().first{it["id"]==alias}
        writableDatabase.execSQL("UPDATE lines SET name=? WHERE alias=?",arrayOf(label.ifEmpty{"卡 "+line["slot"]},alias))
        allLines()
    }
    @Synchronized fun configureLine(lineId:String,action:String) {
        val target=line(lineId) ?: throw IllegalArgumentException("线路不存在")
        val db=writableDatabase
        when(action) {
            "default" -> db.execSQL("INSERT OR REPLACE INTO line_preferences(name,line_id) VALUES('default',?)",arrayOf(lineId))
            "no-default" -> db.execSQL("DELETE FROM line_preferences WHERE name='default' AND line_id=?",arrayOf(lineId))
            "enable","disable" -> db.execSQL("UPDATE lines SET enabled=? WHERE line_id=?",arrayOf(if(action=="enable")1 else 0,lineId))
            "first" -> db.execSQL("UPDATE lines SET sort_order=(SELECT min(sort_order)-1 FROM lines) WHERE line_id=?",arrayOf(lineId))
            "confirm" -> {require(target["present"]==true);confirmLine(lineId)}
            "follow-slot","confirm-sim" -> {
                registry.setSlotTakeover(db,target["deviceId"] as String,target["slot"] as Int,lineId,action=="follow-slot")
            }
            else -> throw IllegalArgumentException("未知线路操作")
        }
    }

    @Synchronized fun confirmLine(lineId:String) {
        writableDatabase.execSQL("UPDATE lines SET confirmed=1 WHERE line_id=? AND present=1",arrayOf(lineId))
    }
    @Synchronized fun bindLocalSend(requestId:String,alias:Int,lineId:String?=null,expectedBinding:String?=null):Int {
        val line=allLines().single{it["id"]==alias && it["deviceId"]=="server" && it["smsAvailable"]==true && (lineId==null || it["lineId"]==lineId)}
        val slot=line["slot"] as Int
        val sub=line["subscriptionId"] as Int
        require(expectedBinding==null || line["simBinding"]==expectedBinding) { "所选卡槽的 SIM 已变化，请重新选择" }
        bindSubmission(requestId,slot,sub)
        return slot
    }
    @Synchronized fun bindSubmission(requestId:String,slot:Int,sub:Int) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO sms_bindings(request_id,slot,sub) VALUES(?,?,?)",arrayOf(requestId,slot,sub))
        require(expectedSub(requestId,slot)==sub) {"线路绑定已变化"}
    }
    @Synchronized fun expectedSub(requestId:String,slot:Int):Int? =
        readableDatabase.rawQuery("SELECT slot,sub FROM sms_bindings WHERE request_id=?",arrayOf(requestId)).use { c->
            if(c.moveToFirst()){require(c.getInt(0)==slot);c.getInt(1)} else null
        }

    private fun rows(sql:String,args:Array<String>?=null,withLabels:Boolean=false):List<SmsRow> = readableDatabase.rawQuery(sql,args).use {
        val legacyLines by lazy { legacySmsLines() }
        val currentSubscriptions by lazy {
            readableDatabase.rawQuery("SELECT alias,sub FROM lines WHERE present=1",null).use { c ->
                buildMap { while(c.moveToNext())put(c.getInt(0),c.getInt(1)) }
            }
        }
        buildList { while(it.moveToNext()) {
            val row=gson.fromJson(it.getString(0),SmsRow::class.java)
            if(!withLabels) {
                add(row)
            } else {
                val legacy=if(row.lineLabel==null)legacyLines[row.sim] else null
                val sub=row.sourceSubscription ?: legacy?.sub
                val alias=if(sub==null || currentSubscriptions[row.sim]==sub)row.sim else null
                add(row.copy(sim=alias,lineLabel=row.lineLabel ?: legacy?.label,sourceSubscription=null))
            }
        } }
    }
    private data class ArchivedSmsLine(val sub:Int,val label:String)
    private fun legacySmsLines():Map<Int,ArchivedSmsLine> = readableDatabase.rawQuery(
        "SELECT legacy_alias,sub,phone_name || ' · ' || sim_name FROM sim_history WHERE legacy_alias IS NOT NULL",null
    ).use { c -> buildMap { while(c.moveToNext())put(c.getInt(0),ArchivedSmsLine(c.getInt(1),c.getString(2))) } }

    // All rows returned by a paged query must be in scope before LIMIT is applied.
    private fun scope(devices:Set<String>?):String = when {
        devices==null -> ""
        devices.isEmpty() -> " AND 0"
        else -> devices.joinToString(prefix=" AND device IN (",postfix=")") { DatabaseUtils.sqlEscapeString(it) }
    }
    fun page(before:Long,devices:Set<String>?=null)=rows("SELECT row FROM history WHERE seq<?"+scope(devices)+" ORDER BY seq DESC LIMIT 200",arrayOf(before.toString()),withLabels=true)
    fun forEachBadgeRow(devices:Set<String>,consume:(SmsBadgeRow)->Unit) {
        // Read only authorized rows; Gson skips body/name fields for this projection.
        // No pagination cap: older unread conversations still contribute to the badge.
        for(table in listOf("history","sends"))readableDatabase.rawQuery("SELECT row FROM $table WHERE 1"+scope(devices),null).use { c ->
            while(c.moveToNext())consume(gson.fromJson(c.getString(0),SmsBadgeRow::class.java))
        }
    }
    fun visibleAddresses(devices:Set<String>):Set<String> {
        val filter=scope(devices)
        val query="SELECT address FROM history WHERE address IS NOT NULL"+filter+" UNION SELECT address FROM sends WHERE address IS NOT NULL"+filter
        return readableDatabase.rawQuery(query,null).use { c -> buildSet { while(c.moveToNext())add(c.getString(0)) } }
    }
    fun pageCursor(id:String):Long {
        val device=if(id.startsWith("xia:"))"peer" else id.substringBeforeLast(':')
        return scalar("SELECT seq FROM history WHERE device=? AND source_id=?",device,id.substringAfterLast(':'))!!.toLong()
    }
    fun outgoing(devices:Set<String>?=null)=rows("SELECT row FROM sends WHERE 1"+scope(devices)+" ORDER BY rowid DESC LIMIT 100",withLabels=true)
    fun sent(id:String,devices:Set<String>?=null)=rows("SELECT row FROM sends WHERE id=?"+scope(devices),arrayOf(id)).firstOrNull()
    @Synchronized fun queue(id:String,address:String,body:String,sim:Int,expectedBinding:String?=null):SmsRow {
        sent(id)?.let {require(it.address==address && it.body==body && it.sim==sim);return it}
        val line=lines().singleOrNull{it["id"]==sim && it["smsAvailable"]==true} ?: throw IllegalArgumentException("手机或线路不可用")
        require(expectedBinding==null || line["simBinding"]==expectedBinding) { "所选卡槽的 SIM 已变化，请重新选择" }
        val row=SmsRow(id,address,address,null,body,System.currentTimeMillis(),false,true,sim,"accepted",sourceSubscription=line["subscriptionId"] as Int,lineLabel=line["name"] as String)
        writableDatabase.execSQL("INSERT INTO sends(id,row,sub,phase,device,slot,address) VALUES(?,?,?,'queued',?,?,?)",
            arrayOf(id,gson.toJson(row),line["subscriptionId"],line["deviceId"],line["slot"],address))
        wakePeer(line["deviceId"] as String)
        return row
    }

    internal fun wakePeer(device: String) {
        peerWaits[device]?.complete(Unit)
    }

    internal suspend fun syncWithOptionalWait(token: String, packet: JSONObject): JSONObject {
        if (!packet.optBoolean("idleWait") || packet.optInt("protocol") < 3) return sync(token, packet)
        val device = deviceForToken(token) ?: throw SecurityException("设备授权已撤销")
        val wake = CompletableDeferred<Unit>()
        // Register before checking the queues, so a committed job cannot be missed
        // between producing the sync response and suspending the request.
        peerWaits.put(device, wake)?.complete(Unit)
        try {
            val reply = sync(token, packet)
            if (reply.has("job") || reply.optJSONObject("directory")?.has("job") == true ||
                (reply.optJSONArray("inspect")?.length() ?: 0) > 0) return reply
            // Stay below the 15-second presence threshold and the client's HTTP deadline.
            withTimeoutOrNull(10_000) { wake.await() }
            if (deviceForToken(token) != device) throw SecurityException("设备授权已撤销")
            return reply.put("idleWaited", true)
        } finally {
            peerWaits.remove(device, wake)
        }
    }
    private fun finish(owner:String,id:String,state:String) {
        val old=rows("SELECT row FROM sends WHERE device=? AND id=?",arrayOf(owner,id)).firstOrNull()?:return
        if(old.state in setOf("failed","delivered") || (old.state=="sent" && state !in setOf("sent","delivered","failed")))return
        writableDatabase.execSQL("UPDATE sends SET row=?,phase=? WHERE device=? AND id=? AND phase!='queued'",arrayOf(gson.toJson(old.copy(state=state)),PeerDeliveryPolicy.phase(state),owner,id))
    }

    // Gson can create an instance with null values in non-null Kotlin fields.
    // Validate the untrusted wire record before accepting it into durable history.
    private fun receivedRow(json:JSONObject):SmsRow {
        val id=requireNotNull(json.opt("id") as? String)
        val address=requireNotNull(json.opt("address") as? String)
        val body=requireNotNull(json.opt("body") as? String)
        require(id.removePrefix("sms:").toLongOrNull()?.let{it>0}==true && address.length<=256 && body.length<=200000)
        val date=requireNotNull(json.opt("date") as? Number).toLong()
        val incoming=requireNotNull(json.opt("incoming") as? Boolean)
        val read=requireNotNull(json.opt("read") as? Boolean)
        val display=(json.opt("display") as? String) ?: address
        val sender=json.opt("name") as? String
        require(display.length<=512 && (sender?.length?:0)<=512)
        val state=(json.opt("state") as? String) ?: "unknown"
        require(state in setOf("received","accepted","sent","failed","delivered","unknown"))
        return SmsRow(id,address,display,sender,body,date,incoming,read,
            (json.opt("sim") as? Number)?.toInt(),state,json.opt("creator") as? String,
            json.opt("error") as? String,(json.opt("sourceSubscription") as? Number)?.toInt())
    }

    @Synchronized fun sync(token:String,b:JSONObject):JSONObject {
        val device=deviceForToken(token) ?: throw SecurityException("设备授权已撤销")
        val now = System.currentTimeMillis()
        val reply = syncSms(device, b, now)
        if (b.getJSONArray("rows").length() > 0) pushReady.trySend(Unit)
        registry.seen(device, now)
        if(b.optInt("protocol")>=3) b.optJSONObject("directory")?.let { packet->
            runCatching { directory().sync(device,packet) }.onSuccess { reply.put("directory",it) }
        }
        return reply
    }

    private fun syncSms(device: String, b: JSONObject, now: Long): JSONObject {
        val slots=DeviceRegistry.slotMap(b.getJSONObject("slots"))
        val list=b.getJSONArray("rows");require(list.length()<=40)
        val protocol=b.optInt("protocol",1)
        val db=writableDatabase
        db.beginTransaction()
        try{
            registry.observe(db,device,slots)
            val pushAfter = if (list.length() > 0) scalar("SELECT push_after FROM devices WHERE device=?", device)!!.toLong() else 0L
            val bindings=if(list.length()>0)subscriptionLines(device) else emptyMap()
            val liveSlots by lazy {
                db.rawQuery("SELECT l.slot,l.alias,d.label || ' · ' || l.name FROM lines l JOIN devices d ON l.device=d.device WHERE l.device=? AND l.present=1",arrayOf(device)).use { c ->
                    buildMap { while(c.moveToNext())put(c.getInt(0),SmsLine(c.getInt(1),c.getString(2))) }
                }
            }
            val legacyLines by lazy { legacySmsLines() }
            for(i in 0 until list.length()) {
                val r=receivedRow(requireNotNull(list.optJSONObject(i)))
                val source=r.id.removePrefix("sms:").toLong()
                val previous=rows("SELECT row FROM history WHERE device=? AND source_id=?",arrayOf(device,source.toString())).firstOrNull()
                if(previous==null && r.incoming && r.date>=pushAfter) db.execSQL("INSERT OR IGNORE INTO push_events(device,id,address) VALUES(?,?,?)",arrayOf(device,source,r.address))
                val line=if(r.sourceSubscription!=null)bindings[r.sourceSubscription]
                    else liveSlots[r.sim]
                val publicId=(if(device=="peer")"xia" else device)+":"+source
                val alias=previous?.sim ?: line?.alias
                val legacy=if(previous?.lineLabel==null)legacyLines[previous?.sim] else null
                val label=previous?.lineLabel ?: legacy?.label ?: line?.label
                val json=gson.toJson(r.copy(id=publicId,sim=alias,sourceSubscription=previous?.sourceSubscription ?: legacy?.sub ?: r.sourceSubscription ?: if(previous==null)slots[r.sim] else null,lineLabel=label))
                if(previous!=null) db.execSQL("UPDATE history SET row=?,address=? WHERE device=? AND source_id=?",arrayOf(json,r.address,device,source))
                else db.execSQL("INSERT INTO history(device,source_id,row,address) VALUES(?,?,?,?)",arrayOf(device,source,json,r.address))
            }
            val response=JSONObject().put("deviceId",device).put("protocol",minOf(3,protocol))
            val receipts=b.optJSONArray("receipts")?:JSONArray();require(receipts.length()<=100)
            val acked=JSONArray()
            for(i in 0 until receipts.length()) {
                val id=receipts.getString(i);require(id.matches(JOB))
                db.execSQL("UPDATE sends SET phase='handed' WHERE device=? AND id=? AND phase='offered'",arrayOf(device,id))
                acked.put(id)
            }
            response.put("acked",acked)
            val states=b.getJSONObject("states");require(states.length()<=100)
            states.keys().forEach { id->
                val state=states.getString(id)
                val phase=scalar("SELECT phase FROM sends WHERE device=? AND id=?",device,id)
                if(phase!=null && PeerDeliveryPolicy.acceptState(phase,state))finish(device,id,state)
            }
            val queued=rows(if(protocol>=2)"SELECT row FROM sends WHERE phase IN ('offered','queued') AND device=? ORDER BY CASE phase WHEN 'offered' THEN 0 ELSE 1 END,rowid LIMIT 1" else "SELECT row FROM sends WHERE phase='queued' AND device=? ORDER BY rowid LIMIT 1",arrayOf(device)).firstOrNull()
            if(queued!=null) {
                db.rawQuery("SELECT sub,slot,phase FROM sends WHERE device=? AND id=?",arrayOf(device,queued.id)).use { c->
                    check(c.moveToFirst())
                    val sub=c.getInt(0)
                    val slot=if(c.isNull(1))queued.sim!!-100 else c.getInt(1)
                    val offered=c.getString(2)=="offered"
                    db.execSQL("UPDATE sends SET phase=? WHERE device=? AND id=?",arrayOf(if(protocol>=2)"offered" else "handed",device,queued.id))
                    if(!offered && (now-queued.date !in 0..20000 || slots[slot]!=sub)) finish(device,queued.id,"failed")
                    else {
                        db.execSQL("UPDATE sends SET row=? WHERE device=? AND id=?",arrayOf(gson.toJson(queued.copy(state="unknown")),device,queued.id))
                        // Old clients see only their own slots encoded as 101..104 on the wire.
                        response.put("job",JSONObject(gson.toJson(queued)).put("slot",slot).put("sim",slot+100)
                            .put("sub",sub).put("expires",queued.date+20000).put("protocol",minOf(3,protocol)))
                    }
                }
            }
            val inspect=db.rawQuery("SELECT id FROM sends WHERE phase IN ('handed','offered','sent') AND device=? ORDER BY checked,rowid LIMIT 100",arrayOf(device)).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            inspect.forEach {db.execSQL("UPDATE sends SET checked=? WHERE device=? AND id=?",arrayOf(now,device,it))}
            response.put("inspect",JSONArray(inspect))
            val directory = b.optJSONObject("directory")
            fun flag(value: Boolean) = if (value) 1 else 0
            // Presence updates in memory on every successful sync. Persist a snapshot
            // at most every 30 seconds unless a capability or device detail changed.
            db.execSQL("""
                UPDATE devices SET last_seen=?1, protocol=?2, model=COALESCE(NULLIF(?3,''),model), os=?4,
                    sms_read=?5, sms_send=?6, contacts_read=?7, contacts_write=?8, calls_read=?9, voice_version=?10
                WHERE device=?11 AND (
                    last_seen<=?12 OR last_seen>?1 OR protocol<>?2 OR (?3<>'' AND model<>?3) OR os<>?4 OR
                    sms_read<>?5 OR sms_send<>?6 OR contacts_read<>?7 OR contacts_write<>?8 OR calls_read<>?9 OR voice_version<>?10
                )
            """.trimIndent(), arrayOf(now, protocol, b.optString("model").take(80), b.optString("os").take(32),
                flag(b.optBoolean("smsRead", true)), flag(b.optBoolean("smsAvailable", true)),
                flag(directory?.optBoolean("contacts") == true), flag(directory?.optBoolean("write") == true),
                flag(directory?.optBoolean("calls") == true), b.optString("voiceAgentVersion").take(40), device, now - 30_000L))
            db.setTransactionSuccessful()
            return response
        }finally{db.endTransaction()}
    }

    suspend fun awaitPush() {
        // The database survives service restarts. Retain a bounded retry for
        // failed enqueue attempts and drain immediately on committed peer data.
        withTimeoutOrNull(60_000) { pushReady.receive() }
    }

    fun flushPush(): Boolean {
        val pending=readableDatabase.rawQuery("SELECT p.device,p.id,p.address FROM push_events p JOIN devices d ON d.device=p.device WHERE d.revoked=0 ORDER BY p.rowid LIMIT 20",null).use { c->
            buildList { while(c.moveToNext())add(Triple(c.getString(0),c.getString(1),c.getString(2))) }
        }
        for((device,id,address) in pending) {
            if(scalar("SELECT device FROM devices WHERE device=? AND revoked=0",device)==null) continue
            val row=rows("SELECT row FROM history WHERE device=? AND source_id=?",arrayOf(device,id)).firstOrNull()
            val source=if(device=="peer")ctx.getSharedPreferences("peer-hub",0).getString("auth",device) else device
            WebPushWorker.enqueuePeer(ctx,address,"peer-"+source+"-"+id,row,device)
            writableDatabase.delete("push_events","device=? AND id=?",arrayOf(device,id))
        }
        return pending.size == 20
    }
    companion object {
        private val JOB=Regex("[a-fA-F0-9-]{36}")
        @Volatile private var instance:PeerHub?=null
        @Synchronized fun get(ctx:Context)=instance?:PeerHub(ctx.applicationContext).also{instance=it}
    }
}
