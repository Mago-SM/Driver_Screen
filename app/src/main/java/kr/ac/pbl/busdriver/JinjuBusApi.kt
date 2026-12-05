package kr.ac.pbl.busdriver

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/** 사용자 앱과 같은 진주시 공공 API. 키와 요청 URL은 로그에 남기지 않습니다. */
class JinjuBusApi(private val key: String) {
    private val stopCache = mutableMapOf<String, Pair<Long, List<JinjuStop>>>()
    data class Result(val snapshot: Snapshot, val status: String)

    fun update(snapshot: Snapshot, vehicleId: String, previousPosition: VehiclePosition? = null): Result {
        if (key.isBlank()) return Result(snapshot.copy(position = null), "GPS · API 키 입력 필요")
        val now = System.currentTimeMillis()
        val freshPrev = previousPosition?.takeIf {
            GpsTiming.isFresh(it.observedAt, now) && it.passedSequence in snapshot.stops.indices
        }
        return try {
            val params = routeParams(snapshot.routeId)
            val stops = fetchStops(snapshot.routeId, params)
            val vehicles = try {
                fetchVehicles(params)
            } catch (e: Exception) {
                if (freshPrev != null) {
                    val mapped = JinjuGps.enrich(snapshot, stops, emptyList(), vehicleId, now)
                    val age = ((now - freshPrev.observedAt).coerceAtLeast(0) / 1000)
                    return Result(mapped.copy(position = freshPrev), "진주시 GPS 연결 · 위치 ${age}초 전")
                }
                throw e
            }
            val checkNow = System.currentTimeMillis()
            val enriched = JinjuGps.enrich(snapshot, stops, vehicles, vehicleId, checkNow)
            val stabilized = JinjuGps.stabilizePosition(enriched, vehicles, vehicleId, previousPosition, checkNow)
            val finalSnapshot = enriched.copy(position = stabilized)
            val status = if (stabilized != null) {
                "진주시 GPS 연결 · 위치 ${((checkNow - stabilized.observedAt).coerceAtLeast(0) / 1000)}초 전"
            } else {
                "GPS 대기 · 최신 위치·방향·통과 정류장 확인 필요"
            }
            Result(finalSnapshot, status)
        } catch (e: Exception) {
            if (freshPrev != null) {
                val age = ((now - freshPrev.observedAt).coerceAtLeast(0) / 1000)
                return Result(snapshot.copy(position = freshPrev), "진주시 GPS 연결 · 위치 ${age}초 전")
            }
            // GPS 조회 실패가 승하차 인원 갱신을 막지 않도록 분리합니다.
            Result(snapshot.copy(position = null), "GPS 조회 실패 · 키·연결·정류장 정보 확인 필요")
        }
    }

    /** 정류장 좌표만 1시간 캐시에서 채워 넣습니다(기기/가상 GPS 모드에서는 getBusLoc을 호출하지 않음). */
    fun attachStopCoordinates(snapshot: Snapshot): Pair<Snapshot, Boolean> {
        if (snapshot.stops.all { JinjuGps.coordinateValid(it.latitude, it.longitude) }) return snapshot to true
        if (key.isBlank()) return snapshot to false
        return runCatching {
            val params = routeParams(snapshot.routeId)
            val stops = fetchStops(snapshot.routeId, params)
            val mapped = JinjuGps.mapStops(snapshot, stops)
            snapshot.copy(stops = mapped) to true
        }.getOrDefault(snapshot to false)
    }

    fun filterVehicles(routeId: String, direction: String, choices: List<Api.Choice>): List<Api.Choice> {
        if (key.isBlank() || choices.size <= 1) return choices
        return runCatching {
            val params = routeParams(routeId)
            val stops = fetchStops(routeId, params)
            val vehicles = fetchVehicles(params)
            JinjuGps.filterVehiclesByDirection(choices, stops, vehicles, direction)
        }.getOrDefault(choices)
    }

    private fun routeParams(routeId: String): Map<String, String> {
        val parts = routeId.split(':')
        require(parts.size == 3 && parts[0] == "jinju")
        return mapOf("routeNo" to parts[1], "suptNo" to parts[2])
    }

    private fun fetchStops(routeId: String, params: Map<String, String>): List<JinjuStop> {
        val now = System.currentTimeMillis()
        return stopCache[routeId]?.takeIf { now - it.first < 3_600_000L }?.second ?: run {
            val a = request("getRouteBsta", params).getJSONObject("routeBsta").getJSONArray("bsta")
            (0 until a.length()).map { i -> a.getJSONObject(i).let {
                JinjuStop(it.optString("bstaSrvcId"), it.optString("drct"), it.optInt("sqno", -1),
                    number(it,"lttd"), number(it,"lgtd"), it.optString("bstaNm"))
            } }.also {
                if (stopCache.size >= 16) stopCache.clear()
                stopCache[routeId] = now to it
            }
        }
    }

    private fun fetchVehicles(params: Map<String, String>): List<JinjuVehicle> {
        val a = request("getBusLoc", params).getJSONObject("busLoc").getJSONArray("bus")
        return (0 until a.length()).map { i -> a.getJSONObject(i).let {
            JinjuVehicle(it.optString("vhno"), it.optString("pasgBstaSrvcId"), it.optString("drct"),
                number(it,"lttd"), number(it,"lgtd"), it.optString("altrDtm"), it.optString("drctNm"))
        } }
    }

    private fun number(j: JSONObject, key: String) = j.optString(key).toDoubleOrNull()
    private fun request(endpoint: String, params: Map<String, String>): JSONObject {
        val query = (mapOf("serviceKey" to key) + params).entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val connection = URI("https://apis.data.go.kr/5310000/jinjubus/$endpoint?$query").toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10000; connection.readTimeout = 10000
            connection.instanceFollowRedirects = false
            check(connection.responseCode == 200)
            val raw = connection.inputStream.bufferedReader().use { reader ->
                val text = StringBuilder(); val buffer = CharArray(8192)
                while (true) { val n = reader.read(buffer); if (n < 0) break; text.append(buffer, 0, n); check(text.length <= 2_000_000) }
                text.toString()
            }
            return JSONObject(raw).also { check(it.optString("resultCode") == "200") }
        } finally { connection.disconnect() }
    }
}
