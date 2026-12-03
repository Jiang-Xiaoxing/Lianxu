package app.lianxu.independent

import com.google.gson.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class MigrationScaleAndroidTest {
    @Test fun legacyArchiveDropsSixtyThousandObsoleteRowsOnAndroid() {
        val root=JsonParser.parseString("""{"scope":"all","roles":[{"tables":{},"preferences":{}}],"preferences":{},"models":[],"selections":{},"includesKeys":false}""").asJsonObject
        val tables=root["roles"].asJsonArray.single().asJsonObject["tables"].asJsonObject
        val old=JsonArray().apply{repeat(20000){n->add(JsonObject().apply{addProperty("source",n)})}}
        for(name in listOf("memory_history","message_history","companion_uses"))tables.add(name,old)
        val bytes=ByteArrayOutputStream().also{BackupArchive.write(root,emptyMap(),it)}.toByteArray()
        BackupArchive.read(bytes.inputStream()).use { pack ->
            val kept=pack.roles.single().asJsonObject["tables"].asJsonObject
            assertEquals(setOf("companion_uses"),kept.keySet())
            assertTrue(kept["companion_uses"].asJsonArray.isEmpty)
        }
    }
    @Test fun threeThousandInterpretationsRetainTheirHistoricalDependenciesOnAndroid() {
        val rows=(1L..3000L).map { id ->
            val source=SourceRef("a",id,1)
            val evidence=buildList{
                add(RoleEvidence(source))
                if(id>1)add(RoleEvidence(SourceRef("a",id-1,1),"interpretation",interpretationRevision=1))
            }
            val flow=RoleUnderstanding(appraisal=null,feelings=emptyList(),goal=null,choices=emptyList(),selected="",
                judgment=RoleJudgment("合成判断","inference",evidence),feedback=emptyList(),learning=null,
                usedLearningIds=emptyList(),consideredLearningIds=emptyList(),future=null,dependencies=evidence)
            RoleReplayRow(source,ExperienceProposal(understanding=flow),false,null,null,null,null,"原话",id)
        }
        val known=rows.associate{it.source.turnId to it.source}
        assertEquals(3000,replayRoleHistory("a",rows,emptyList(),known).entries.size)
        assertEquals(999,replayRoleHistory("a",rows,emptyList(),known-1000L).entries.size)
    }
}
