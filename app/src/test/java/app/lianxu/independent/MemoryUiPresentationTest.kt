package app.lianxu.independent
import org.junit.Test
import org.junit.Assert.assertEquals
import java.time.ZoneId
class MemoryUiPresentationTest {
 @Test fun detailClarityLabels(){assertEquals("快忘了",memoryUiClarityLabel(19.0));assertEquals("记得很牢",memoryUiClarityLabel(80.0))}
 @Test fun clarityBoundaries(){listOf(100.0 to 0,80.0 to 0,79.0 to 1,50.0 to 1,49.0 to 2,20.0 to 2,19.0 to 3,0.0 to 3).forEach{assertEquals(it.second,memoryUiLevel(it.first))}}
 @Test fun calendarBoundaries(){val now=java.time.Instant.parse("2026-11-11T04:00:00Z").toEpochMilli();val zone=ZoneId.of("Asia/Shanghai");assertEquals("今天",memoryUiGroup(now,now,zone));assertEquals("这周",memoryUiGroup(now-6*86400000L,now,zone));assertEquals("更早",memoryUiGroup(now-7*86400000L,now,zone))}
 @Test fun timeFormats(){
  fun at(day:Int,hour:Int=10,minute:Int=20)=java.time.LocalDateTime.of(2026,11,day,hour,minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
  assertEquals("10:20",memoryUiTime(at(11),at(11)))
  assertEquals("周二",memoryUiTime(at(10),at(11)))
  assertEquals("11月1日",memoryUiTime(at(1),at(11)))
 }
 @Test fun sourceDatePeriodBoundaries(){
  listOf(0 to "上午",11 to "上午",12 to "下午",17 to "下午",18 to "晚上",23 to "晚上").forEach{(hour,period)->
   val at=java.time.LocalDateTime.of(2026,11,11,hour,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
   assertEquals("11月11日"+period,memoryUiSourceDate(at))
  }
 }
 @Test fun timelineDateSameYearOmitsYearAndCrossYearIncludesYear(){
  val zone=ZoneId.of("Asia/Shanghai")
  fun at(y:Int,m:Int,d:Int,h:Int=12)=java.time.LocalDateTime.of(y,m,d,h,0).atZone(zone).toInstant().toEpochMilli()
  val now=at(2026,12,20)
  assertEquals("3月5日",memoryTimelineDate(at(2026,3,5),now,zone))
  assertEquals("12月20日",memoryTimelineDate(at(2026,12,20)+60_000L,now,zone))
  assertEquals("2025年12月31日",memoryTimelineDate(at(2025,12,31),now,zone))
  assertEquals("1月1日",memoryTimelineDate(at(2026,1,1),now,zone))
  assertEquals("2024年2月29日",memoryTimelineDate(at(2024,2,29),now,zone))
 }
 @Test fun cosmicClarityLabelsMatchFourLevels(){
  assertEquals("明亮",memoryCosmicClarityLabel(100.0))
  assertEquals("明亮",memoryCosmicClarityLabel(80.0))
  assertEquals("澄澈",memoryCosmicClarityLabel(79.9))
  assertEquals("澄澈",memoryCosmicClarityLabel(50.0))
  assertEquals("微朦",memoryCosmicClarityLabel(49.9))
  assertEquals("微朦",memoryCosmicClarityLabel(20.0))
  assertEquals("渐淡",memoryCosmicClarityLabel(19.9))
  assertEquals("渐淡",memoryCosmicClarityLabel(0.0))
 }
}
