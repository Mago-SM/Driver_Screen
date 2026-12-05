package kr.ac.pbl.busdriver
import org.junit.Assert.*
import org.junit.Test

class GpsTimingTest {
    private val now = 1_000_000L
    private val stops = listOf(Stop(0,"출발",35.0,128.0),Stop(1,"도착",35.001,128.0))
    @Test fun freshBoundariesMatchPassengerApp() {
        assertTrue(GpsTiming.isFresh(now-120000,now))
        assertFalse(GpsTiming.isFresh(now-120001,now))
        assertTrue(GpsTiming.isFresh(now+60000,now))
        assertFalse(GpsTiming.isFresh(now+60001,now))
        assertFalse(GpsTiming.isFresh(0,now))
    }
    @Test fun repeatedPositionCannotExtendExpiry() {
        val g=GpsProgress()
        val position=VehiclePosition(35.000865,128.0,now,0)
        g.update(stops,position,now+31000)
        assertTrue(g.live);assertEquals(1,g.alertSequence)
        assertEquals(89001L,GpsTiming.expiresIn(position.observedAt,now+31000))
        g.update(stops,position,now+120000)
        assertTrue(g.live);assertEquals(1L,GpsTiming.expiresIn(position.observedAt,now+120000))
        g.update(stops,position,now+120001)
        assertFalse(g.live);assertNull(g.alertSequence)
    }
    @Test fun smallClockDifferenceDoesNotDisconnect() {
        val g=GpsProgress()
        g.update(stops,VehiclePosition(35.000865,128.0,now+10000,0),now)
        assertTrue(g.live)
        assertEquals(130001L,GpsTiming.expiresIn(now+10000,now))
    }
    @Test fun jinjuMappingAllowsNinetySecondUpdateDelay() {
        val timestamp=JinjuGps.timestamp("20261201120000")!!
        val s=Snapshot("test","1","jinju:343:0","343","하행",
            listOf(Stop(0,"출발",id="A",directionCode="1",apiOrder=1),Stop(1,"도착",id="B",directionCode="1",apiOrder=2)),emptyList(),0)
        val mapped=listOf(JinjuStop("A","1",1,35.0,128.0),JinjuStop("B","1",2,35.001,128.0))
        val v=JinjuVehicle("TEST","A","1",35.000865,128.0,"20261201120000")
        val result=JinjuGps.enrich(s,mapped,listOf(v),"TEST",timestamp+90000)
        assertNotNull(result.position)
        val g=GpsProgress();g.update(result.stops,result.position,timestamp+90000)
        assertEquals(1,g.alertSequence)
        assertNull(JinjuGps.enrich(s,mapped,listOf(v),"TEST",timestamp+120001).position)
    }
}
