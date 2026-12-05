package kr.ac.pbl.busdriver
import org.junit.Assert.*
import org.junit.Test

class JinjuGpsTest {
    private val now = JinjuGps.timestamp("20261201120000")!!
    private val stops = listOf(Stop(0,"출발",id="A",directionCode="1",apiOrder=1),Stop(1,"도착",id="B",directionCode="1",apiOrder=2))
    private val publicStops = listOf(JinjuStop("B","2",1,36.0,129.0),JinjuStop("B","1",2,35.001,128.0),JinjuStop("A","1",1,35.0,128.0))
    private val counts = Counts(listOf(0,2),listOf(0,0),listOf(0,1))
    private val snapshot = Snapshot("test","1","jinju:343:0","343","하행",stops,emptyList(),0,counts)
    private val vehicle = JinjuVehicle("TEST","A","1",35.000865,128.0,"20261201120000")
    @Test fun exactIdentityKeepsCountsAndProducesArrivalAlert() {
        val result = JinjuGps.enrich(snapshot,publicStops,listOf(vehicle),"TEST",now)
        assertEquals(35.001,result.stops[1].latitude!!,0.000001)
        assertSame(counts,result.serverCounts)
        val gps=GpsProgress();gps.update(result.stops,result.position,now)
        assertEquals(1,gps.alertSequence)
        assertEquals(1,result.counts().displayAlighting(1))
    }
    @Test fun oldWrongVehicleWrongDirectionAndInvalidCoordinatesCannotAlert() {
        for(v in listOf(vehicle.copy(updatedAt="20261201115759"),vehicle.copy(id="OTHER"),
            vehicle.copy(direction="2"),vehicle.copy(latitude=Double.NaN),vehicle.copy(stopId="UNKNOWN"))) {
            assertNull(JinjuGps.enrich(snapshot,publicStops,listOf(v),"TEST",now).position)
        }
    }
    @Test fun repeatedStopDoesNotGuessProgress() {
        val repeated = snapshot.copy(stops=stops+Stop(2,"출발 재방문",id="A",directionCode="1",apiOrder=3),serverCounts=null)
        val result=JinjuGps.enrich(repeated,publicStops+JinjuStop("A","1",3,35.0,128.0),listOf(vehicle),"TEST",now)
        assertNull(result.position)
    }
    @Test fun missingOrAmbiguousStopMappingFailsClosed() {
        for(data in listOf(publicStops.dropLast(1),publicStops+publicStops.last())) {
            assertThrows(IllegalStateException::class.java) {
                JinjuGps.enrich(snapshot,data,listOf(vehicle),"TEST",now)
            }
        }
    }
    @Test fun koreaTimeAndFutureLimits() {
        assertEquals(now,JinjuGps.timestamp("2026-12-01 12:00:00"))
        assertEquals(now,JinjuGps.timestamp("2026-12-01T03:00:00Z"))
        assertNull(JinjuGps.timestamp("not a timestamp"))
        assertNull(JinjuGps.enrich(snapshot,publicStops,listOf(vehicle.copy(updatedAt="20261201120101")),"TEST",now).position)
    }
    @Test fun filterVehiclesByDirectionUsesDrctThenTerminusThenStopIdWithFallback() {
        val routeStops = listOf(
            JinjuStop("S1","2",1,35.0,128.0,"덕산아파트/대아중고등학교"),
            JinjuStop("S2","2",2,35.001,128.0,"공영차고지"),
            JinjuStop("D1","1",1,35.001,128.0,"공영차고지"),
            JinjuStop("D2","1",2,35.0,128.0,"덕산아파트/대아중고등학교")
        )
        val choices = listOf(
            Api.Choice("5431","5431 · 공영차고지"),
            Api.Choice("5419","5419 · 덕산아파트/대아중고등학교")
        )
        // 1) drct 코드 기준 필터링
        val byDrct = listOf(
            JinjuVehicle("5431","S1","2",35.0,128.0,"20261201120000","공영차고지"),
            JinjuVehicle("5419","D1","1",35.0,128.0,"20261201120000","덕산아파트/대아중고등학교")
        )
        assertEquals(listOf("5431"), JinjuGps.filterVehiclesByDirection(choices, routeStops, byDrct, "상행").map { it.id })
        assertEquals(listOf("5419"), JinjuGps.filterVehiclesByDirection(choices, routeStops, byDrct, "하행").map { it.id })
        // 2) drct가 비어 있어도 종점명(drctNm)으로 필터링
        val byName = byDrct.map { it.copy(direction = "") }
        assertEquals(listOf("5431"), JinjuGps.filterVehiclesByDirection(choices, routeStops, byName, "상행").map { it.id })
        assertEquals(listOf("5419"), JinjuGps.filterVehiclesByDirection(choices, routeStops, byName, "하행").map { it.id })
        // 3) 일치 차량이 0대이면 전체 목록으로 안전 폴백
        val onlyDown = listOf(Api.Choice("5419","5419 · 덕산아파트/대아중고등학교"))
        assertEquals(listOf("5419"), JinjuGps.filterVehiclesByDirection(onlyDown, routeStops, byDrct, "상행").map { it.id })
    }
    @Test fun stabilizePositionKeepsFreshFixAcrossTransientGlitchesOnly() {
        val prev = VehiclePosition(35.0005, 128.0, now, 0)
        val mapped = JinjuGps.enrich(snapshot, publicStops, emptyList(), "TEST", now + 10_000)
        // 1) 일시 누락(차량 목록에서 잠깐 빠짐) -> 120초 이내면 직전 위치 유지
        assertEquals(prev, JinjuGps.stabilizePosition(mapped, emptyList(), "TEST", prev, now + 10_000))
        // 2) 네트워크 오류(vehicles == null) -> 120초 이내면 직전 위치 유지
        assertEquals(prev, JinjuGps.stabilizePosition(mapped, null, "TEST", prev, now + 10_000))
        // 3) 캐시 서버 역전(직전보다 이전 시각) -> 직전 최신 위치 유지
        val older = JinjuGps.enrich(snapshot, publicStops, listOf(vehicle.copy(updatedAt = "20261201115950")), "TEST", now + 10_000)
        assertEquals(prev, JinjuGps.stabilizePosition(older, listOf(vehicle), "TEST", prev, now + 10_000))
        // 4) 반대 방향 차량으로 바뀌면 유지하지 않고 해제
        val wrongDir = listOf(vehicle.copy(direction = "2"))
        assertNull(JinjuGps.stabilizePosition(mapped, wrongDir, "TEST", prev, now + 10_000))
        // 5) 120초 만료 시에는 반드시 해제
        assertNull(JinjuGps.stabilizePosition(mapped, emptyList(), "TEST", prev, now + 120_001))
    }
}
