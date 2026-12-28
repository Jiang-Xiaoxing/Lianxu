package app.lianxu.independent

import com.google.gson.*
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Test
import org.junit.Assert.*

class RoleArchiveTest {
    private fun root()=JsonParser.parseString("""{"scope":"role","character":{"id":"synthetic","name":"林澈","bio":"25岁虚构成年人","prompt":"不编造共同经历","tone":0},"prompts":{},"records":{}}""").asJsonObject
    private fun archive(root:JsonObject)=ByteArrayOutputStream().also{RoleArchive.write(root,it)}.toByteArray()
    private fun fails(block:()->Unit){assertTrue(runCatching(block).isFailure)}
    @Test fun oldHistoryRowsAreIgnoredWhileUnknownRecordTablesStillFail() {
        val role=root()
        role.addProperty("scope","records")
        val records=role["records"].asJsonObject
        RoleArchive.tables.keys.forEach { records.add(it,JsonArray()) }
        val expected=records.deepCopy()
        listOf("memory_history","message_history").forEach {
            records.add(it,JsonArray().apply { add(JsonObject().apply { addProperty("body","旧内容") }) })
        }
        assertEquals(expected,RoleArchive.read(archive(role).inputStream()).root()["records"])
        records.add("unexpected_table",JsonArray())
        fails { archive(role) }
    }
    @Test fun thinkingPromptIsOptionalAndRoundTripsWithChatAgreements() {
        for(value in listOf("", "保留这条自定义")) {
            val role = RolePrompts(extra="旧补充提示",thinkingPrompt=value)
            val r=root()
            r.add("prompts",JsonParser.parseString(RolePromptStore.encode(role)))
            val imported=RoleArchive.read(archive(r).inputStream()).root()["prompts"].asJsonObject
            assertEquals(value.isNotEmpty(),imported.has("thinkingPrompt"))
            assertEquals(role,RolePromptStore.decode(imported.toString()))
        }
        assertEquals("",RolePromptStore.decode("""{"internalPrompt":"旧功能","extra":"原约定"}""").thinkingPrompt)
    }
    @Test fun fivePromptModuleFieldsRoundTripAndValidateLimits() {
        val role = RolePrompts(
            livingEnabled = false,
            livingOverride = "",
            wechatEnabled = false,
            wechatOverride = "短句口吻",
            thinkingEnabled = false,
            thinkingCleared = true,
            tailAnchorEnabled = false,
            tailAnchorOverride = "回神提醒",
            customTail = "合成尾部约定",
        )
        val r = root()
        r.add("prompts", JsonParser.parseString(RolePromptStore.encode(role)))
        val imported = RoleArchive.read(archive(r).inputStream()).root()["prompts"].asJsonObject
        assertEquals(role, RolePromptStore.decode(imported.toString()))

        val withNull = root().apply {
            add("prompts", JsonObject().apply { add("livingOverride", JsonNull.INSTANCE) })
        }
        assertNull(RolePromptStore.decode(RoleArchive.read(archive(withNull).inputStream()).root()["prompts"].asJsonObject.toString()).livingOverride)

        val tooLong = root().apply {
            add("prompts", JsonObject().apply { addProperty("customTail", "x".repeat(4001)) })
        }
        fails { archive(tooLong) }

        val badBool = root().apply {
            add("prompts", JsonObject().apply { addProperty("livingEnabled", "false") })
        }
        fails { archive(badBool) }
    }
    @Test fun roundTripKeepsUnicodeWithoutExecutingPrompt(){val r=root();r["character"].asJsonObject.addProperty("prompt","只是文本：../../file；不执行脚本")
        val p=RoleArchive.read(archive(r).inputStream());assertEquals("林澈",p.name);assertEquals(r,p.root());assertEquals("role",p.scope)}
    @Test fun traversalAndAbsolutePathsRejected(){listOf("../role.json","/role.json","C:/role.json","a\\..\\role.json","a//role.json").forEach{fails{RoleArchive.entryName(it)}}}
    @Test fun duplicateJsonNamesAndTrailingDataRejected(){listOf("{\"a\":1,\"a\":2}","{} {}","{\"a\":{\"b\":1,\"b\":2}}").forEach{fails{RoleArchive.parse(it.toByteArray())}}}
    @Test fun excessiveNestingRejected(){fails{RoleArchive.parse(("{\"a\":".repeat(35)+"0"+"}".repeat(35)).toByteArray())}}
    @Test fun unknownCredentialFieldsRejected(){val r=root();r.addProperty("api_key","synthetic-no-secret");fails{archive(r)}}
    @Test fun stringsCannotPretendToBeVersionNumbers(){fails{RoleArchive.integer(JsonPrimitive("1"))};fails{RoleArchive.integer(JsonPrimitive(1.5))}}
    @Test fun fieldLimitsAndMissingNameRejected(){val r=root();r["character"].asJsonObject.addProperty("name","x".repeat(31));fails{archive(r)};r["character"].asJsonObject.remove("name");fails{archive(r)}}
    @Test fun unknownZipEntryRejectedBeforeContentIsUsed(){val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->z.putNextEntry(ZipEntry("../role.json"));z.write("{}".toByteArray());z.closeEntry()}}.toByteArray();fails{RoleArchive.read(bytes.inputStream())}}
    @Test fun archiveHashMismatchAndBadVersionRejected(){
        for(version in listOf(1,2)){val raw=root().toString().toByteArray();val m="""{"format":"lianxu-role","version":$version,"scope":"role","size":${raw.size},"sha256":"wrong"}"""
            val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->listOf("manifest.json" to m.toByteArray(),"role.json" to raw).forEach{(n,b)->z.putNextEntry(ZipEntry(n));z.write(b);z.closeEntry()}}}.toByteArray();fails{RoleArchive.read(bytes.inputStream())}}
    }
    @Test fun oversizedStreamRejected(){fails{RoleArchive.read(ByteArray(RoleArchive.MAX_BYTES+1).inputStream())}}
    @Test fun historicalAssistantSelectionRejectsAmbiguousSoftDeletedMatches() {
        fun message(id:Long,body:String)=JsonObject().apply{addProperty("id",id);addProperty("body",body)}
        val snapshot="旧回复原件"
        // a) exact body match wins for the replaced assistant snapshot.
        assertEquals(7L,selectHistoricalAssistantId(listOf(message(7,snapshot),message(8,"其他回复")),setOf(8L),setOf(8L),snapshot))
        // b) a unique unclaimed soft-deleted assistant (partial bubble edit before whole-turn regeneration) is accepted.
        assertEquals(9L,selectHistoricalAssistantId(listOf(message(9,"部分删气泡后的正文")),setOf(9L),emptySet(),snapshot))
        // c) two unclaimed soft-deleted assistants at the same slot are ambiguous and rejected.
        assertNull(selectHistoricalAssistantId(listOf(message(10,"甲"),message(11,"乙")),setOf(10L,11L),emptySet(),snapshot))
        // d) a soft-deleted assistant claimed by another turn is excluded and cannot satisfy the old snapshot.
        assertNull(selectHistoricalAssistantId(listOf(message(12,"其他 turn 的回复")),setOf(12L),setOf(12L),snapshot))
    }
    @Test fun foreignRoleOwnershipRejected(){val r=root();r.addProperty("scope","records");val data=r["records"].asJsonObject;RoleArchive.tables.keys.forEach{data.add(it,JsonArray())}
        data["messages"].asJsonArray.add(JsonParser.parseString("""{"id":1,"friend_id":"another-role","body":"test","mine":1,"created":0}"""));fails{archive(r)}}
}
