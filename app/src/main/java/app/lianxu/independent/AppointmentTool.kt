package app.lianxu.independent

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal object AppointmentTool {
    const val NAME="contact_appointment"
    private fun field(vararg options:String)=mapOf("type" to "string","enum" to options.toList())
    val definition=mapOf("type" to "function","function" to mapOf("name" to NAME,
        "description" to "管理与当前角色的定约。remind 到时结合近况提醒，可每日重复或关联记忆。say 保存必发原话，届时原样发送。改动成功后再确认。"+ContactTime.GUIDE,
        "parameters" to mapOf("type" to "object","additionalProperties" to false,"required" to listOf("action"),
            "properties" to mapOf("action" to field("set","list","update","cancel"),"mode" to field("say","remind"),"repeat" to field("none","daily"),
                "when" to mapOf("type" to "string"),"content" to mapOf("type" to "string"),"id" to mapOf("type" to "string","pattern" to "^R[1-9][0-9]*$"),"memory_id" to mapOf("type" to "string","description" to "本轮可见的 M 编号")))))
    suspend fun run(repo:ProcessingRepository,turn:ChatTurn,args:JSONObject,time:Long,resolve:(String)->String?,active:()->Boolean):Map<String,Any> =repo.tx{db->
        check(active())
        val role=turn.friendId
        check(db.rawQuery("SELECT 1 FROM companion_state WHERE role=? AND policy='enabled'",arrayOf(role)).use{it.moveToFirst()})
        val action=args.getString("action")
        val pending="role=? AND state IN ('queued','running','failed') AND r_number IS NOT NULL"
        if(action=="list"){
            val rows=db.rawQuery("SELECT r_number,kind,not_before,reason,repeats FROM companion_opportunities WHERE $pending ORDER BY not_before",arrayOf(role)).use{c->buildList{while(c.moveToNext())add(mapOf("id" to "R"+c.getInt(0),"mode" to c.getString(1),"when" to ContactTime.clock(c.getLong(2)),"content" to c.getString(3),"repeat" to if(c.getInt(4)==1)"daily" else "none"))}}
            return@tx mapOf("success" to true,"appointments" to rows)
        }
        require(action in setOf("set","update","cancel"))
        fun optional(key:String)=if(args.isNull(key)) null else args.optString(key).takeIf{it.isNotBlank()}
        val key=stableDigest(turn.id+"|"+args.keys().asSequence().sorted().joinToString("|"){k->"$k="+(if(args.isNull(k)) "null" else JSONObject.quote(args.optString(k)))})
        val prior=db.rawQuery("SELECT r_number FROM companion_opportunities WHERE role=? AND request_key=?",arrayOf(role,key)).use{if(it.moveToFirst())it.getInt(0) else null}
        if(prior!=null)return@tx mapOf("success" to true,"id" to "R$prior")
        val number=if(action=="set")ContactSchedule.allocate(db,role) else {
            val id=args.getString("id")
            require(id.matches(Regex("R[1-9][0-9]*")))
            id.drop(1).toInt()
        }
        var kind="remind";var body="";var due=0L;var repeat=false;var memory:String?=null
        if(action!="set"){
            db.rawQuery("SELECT kind,reason,not_before,repeats,memory_id FROM companion_opportunities WHERE $pending AND r_number=?",arrayOf(role,number.toString())).use{c->
                require(c.moveToFirst()){"没有这条待发预约"}
                kind=c.getString(0);body=c.getString(1);due=c.getLong(2);repeat=c.getInt(3)!=0;memory=c.getString(4)
            }
            db.execSQL("UPDATE companion_opportunities SET state='cancelled',owner='' WHERE $pending AND r_number=?",arrayOf<Any>(role,number))
        }
        if(action=="cancel"){
            val id=ContactSchedule.add(db,role,kind,due,body,number,key=key)
            db.execSQL("UPDATE companion_opportunities SET state='cancelled' WHERE id=?",arrayOf(id))
        }else{
            kind=optional("mode")?:kind;body=optional("content")?:body
            optional("when")?.let{due=ContactTime.parse(it,time)}
            val frequency=optional("repeat")?:if(repeat)"daily" else "none"
            require(kind in setOf("remind","say") && frequency in setOf("none","daily") && due>=time && body.isNotBlank() && body.length<=2000)
            if(args.has("memory_id"))memory=optional("memory_id")?.let{requireNotNull(resolve(it.trim()))}
            if(memory!=null){val m=requireNotNull(repo.memory(db,role,requireNotNull(memory)));require(m.valid && m.life==MemoryLife.ACTIVE)}
            require(kind!="say" || frequency=="none" && memory==null)
            val local=Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault())
            ContactSchedule.add(db,role,kind,due,body,number,frequency=="daily",memory,key,local.hour*60+local.minute)
        }
        mapOf("success" to true,"id" to "R$number")
    }
}
