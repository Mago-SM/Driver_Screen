package kr.ac.pbl.busdriver

import org.junit.Assert.*
import org.junit.Test

class DeviceGpsTest {
    private val now = 1_000_000L
    private val stops = listOf(
        Stop(0, "출발", 35.000, 128.0),
        Stop(1, "정류장1", 35.001, 128.0),
        Stop(2, "정류장2", 35.002, 128.0),
        Stop(3, "종점", 35.003, 128.0)
    )
    private fun beforeStop(stopLat: Double, meters: Double) = stopLat - meters / 111194.9266

    @Test fun initialLockApproachingStopTriggersArrivalImmediately() {
        val pos = DeviceGps.resolvePosition(stops, beforeStop(35.002, 15.0), 128.0, 0, initialized = false, now = now)!!
        assertEquals(1, pos.passedSequence)
        val g = GpsProgress()
        g.update(stops, pos, now)
        assertTrue(g.live)
        assertEquals(1, g.current)
        assertEquals(2, g.alertSequence)
    }

    @Test fun stepByStepFakeGpsTriggersAlertArrivalAndDeparture() {
        val g = GpsProgress()
        // 0번 정류장에서 시작
        val p0 = DeviceGps.resolvePosition(stops, 35.000, 128.0, 0, initialized = false, now = now)!!
        g.update(stops, p0, now)
        assertEquals(0, g.current); assertNull(g.alertSequence); assertEquals(0, g.serviceSequence)

        // 1번 정류장 18m 앞 -> 곧 도착 팝업
        val p1 = DeviceGps.resolvePosition(stops, beforeStop(35.001, 18.0), 128.0, g.current, initialized = true, now = now + 1000)!!
        g.update(stops, p1, now + 1000)
        assertEquals(0, g.current); assertEquals(1, g.alertSequence); assertEquals(1, g.serviceSequence)

        // 1번 정류장 3m 앞 -> 도착 판정 + 팝업 해제 + 1번 정류장 인원 유지
        val p2 = DeviceGps.resolvePosition(stops, beforeStop(35.001, 3.0), 128.0, g.current, initialized = true, now = now + 2000)!!
        g.update(stops, p2, now + 2000)
        assertEquals(1, g.current); assertNull(g.alertSequence); assertEquals(1, g.serviceSequence)

        // 1번 정류장에서 30m 출발 -> 다음(2번) 정류장 인원으로 전환
        val p3 = DeviceGps.resolvePosition(stops, beforeStop(35.001, -30.0), 128.0, g.current, initialized = true, now = now + 3000)!!
        g.update(stops, p3, now + 3000)
        assertEquals(1, g.current); assertEquals(2, g.serviceSequence)
    }

    @Test fun jumpingAheadOnFakeGpsMapTriggersTargetStopAlertAndArrival() {
        val g = GpsProgress()
        val start = DeviceGps.resolvePosition(stops, 35.000, 128.0, 0, initialized = false, now = now)!!
        g.update(stops, start, now)
        assertEquals(0, g.current)

        // Fake GPS에서 3번(종점) 정류장 15m 앞으로 바로 점프 -> 즉시 종점 곧 도착 팝업
        val jumpedApproach = DeviceGps.resolvePosition(stops, beforeStop(35.003, 15.0), 128.0, g.current, initialized = true, now = now + 2000)!!
        assertEquals(2, jumpedApproach.passedSequence)
        g.update(stops, jumpedApproach, now + 2000)
        assertEquals(2, g.current); assertEquals(3, g.alertSequence)

        // 3번 정류장 2m 안으로 이동 -> 종점 도착
        val arrived = DeviceGps.resolvePosition(stops, beforeStop(35.003, 2.0), 128.0, g.current, initialized = true, now = now + 3000)!!
        g.update(stops, arrived, now + 3000)
        assertEquals(3, g.current); assertNull(g.alertSequence)
    }

    @Test fun invalidCoordinatesRejected() {
        assertNull(DeviceGps.resolvePosition(stops, 0.0, 0.0, 0, false, now))
        assertNull(DeviceGps.resolvePosition(stops, Double.NaN, 128.0, 0, false, now))
        assertNull(DeviceGps.resolvePosition(listOf(Stop(0, "좌표없음")), 35.0, 128.0, 0, false, now))
    }
}
