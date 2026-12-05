package kr.ac.pbl.busdriver

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class JinjuStop(val id: String, val direction: String, val order: Int, val latitude: Double?, val longitude: Double?, val name: String = "")
data class JinjuVehicle(val id: String, val stopId: String, val direction: String, val latitude: Double?, val longitude: Double?, val updatedAt: String, val directionName: String = "")

/** 서버 인원 배열의 순서를 유지하면서 공식 정류장 식별자로만 좌표를 연결합니다. */
object JinjuGps {
    fun coordinateValid(lat: Double?, lon: Double?) = lat != null && lon != null && lat.isFinite() && lon.isFinite() &&
        lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    fun mapStops(snapshot: Snapshot, stops: List<JinjuStop>): List<Stop> = snapshot.stops.map { stop ->
        require(stop.id.isNotBlank() && stop.directionCode.isNotBlank() && stop.apiOrder > 0) { "정류장 식별 정보 확인 필요" }
        val match = stops.singleOrNull { it.id == stop.id && it.direction == stop.directionCode && it.order == stop.apiOrder }
            ?: error("정류장 순서·방향 불일치")
        require(coordinateValid(match.latitude, match.longitude)) { "정류장 좌표 없음" }
        stop.copy(latitude = match.latitude, longitude = match.longitude)
    }

    fun enrich(snapshot: Snapshot, stops: List<JinjuStop>, vehicles: List<JinjuVehicle>, vehicleId: String, now: Long): Snapshot {
        val mapped = mapStops(snapshot, stops)
        val direction = mapped.map { it.directionCode }.distinct().singleOrNull() ?: error("정류장 방향 불일치")
        val vehicle = vehicles.singleOrNull { it.id == vehicleId }
        val timestamp = vehicle?.let { timestamp(it.updatedAt) }
        // 반복 방문 정류장은 통과 ID만으로 순서를 추측하지 않습니다.
        val passed = vehicle?.let { v -> mapped.singleOrNull { it.id == v.stopId } }
        val position = if (vehicle != null && passed != null && timestamp != null &&
            (vehicle.direction.isBlank() || vehicle.direction == direction) &&
            coordinateValid(vehicle.latitude, vehicle.longitude) && GpsTiming.isFresh(timestamp, now))
            VehiclePosition(vehicle.latitude!!, vehicle.longitude!!, timestamp, passed.sequence) else null
        return snapshot.copy(stops = mapped, position = position)
    }

    /**
     * 공공 API 일시 누락·오류·캐시 역전으로 GPS가 깜빡이지 않도록,
     * 직전 위치가 120초 이내로 유효하면 유지합니다(방향 불일치·120초 만료는 유지하지 않음).
     */
    fun stabilizePosition(
        enriched: Snapshot,
        vehicles: List<JinjuVehicle>?,
        vehicleId: String,
        previousPosition: VehiclePosition?,
        now: Long
    ): VehiclePosition? {
        val freshPrev = previousPosition?.takeIf {
            GpsTiming.isFresh(it.observedAt, now) && it.passedSequence in enriched.stops.indices
        }
        val next = enriched.position
        if (next != null) {
            return if (freshPrev != null && next.observedAt < freshPrev.observedAt) freshPrev else next
        }
        if (freshPrev == null) return null
        if (vehicles == null) return freshPrev
        val direction = enriched.stops.map { it.directionCode }.distinct().singleOrNull()
        val vehicle = vehicles.singleOrNull { it.id == vehicleId } ?: return freshPrev
        if (direction != null && vehicle.direction.isNotBlank() && vehicle.direction != direction) return null
        val ts = timestamp(vehicle.updatedAt)
        if (ts != null && !GpsTiming.isFresh(ts, now)) return null
        return freshPrev
    }

    fun directionCode(direction: String): String? = when (direction) {
        "상행" -> "2"
        "하행" -> "1"
        else -> null
    }

    /** 선택한 상·하행에 맞는 차량만 우선 걸러냅니다. 일치 차량이 없으면 전체 목록을 유지합니다. */
    fun filterVehiclesByDirection(
        choices: List<Api.Choice>,
        stops: List<JinjuStop>,
        vehicles: List<JinjuVehicle>,
        direction: String
    ): List<Api.Choice> {
        val targetCode = directionCode(direction) ?: return choices
        val targetStops = stops.filter { it.direction == targetCode }.sortedBy { it.order }
        val oppositeStops = stops.filter { it.direction.isNotBlank() && it.direction != targetCode }.sortedBy { it.order }
        val targetTerminus = targetStops.lastOrNull()?.name?.trim().orEmpty()
        val oppositeTerminus = oppositeStops.lastOrNull()?.name?.trim().orEmpty()
        val targetStopIds = targetStops.map { it.id }.filter { it.isNotBlank() }.toSet()
        val oppositeStopIds = oppositeStops.map { it.id }.filter { it.isNotBlank() }.toSet()
        val byId = vehicles.associateBy { it.id }

        val matched = choices.filter { choice ->
            val v = byId[choice.id]
            when {
                v != null && v.direction.isNotBlank() -> v.direction == targetCode
                else -> {
                    val dirName = v?.directionName?.trim().orEmpty()
                        .ifBlank { choice.label.substringAfter("·", "").trim() }
                    when {
                        dirName.isNotBlank() && targetTerminus.isNotBlank() && targetTerminus != oppositeTerminus &&
                            dirName == targetTerminus -> true
                        dirName.isNotBlank() && oppositeTerminus.isNotBlank() && targetTerminus != oppositeTerminus &&
                            dirName == oppositeTerminus -> false
                        v != null && v.stopId.isNotBlank() && v.stopId in targetStopIds && v.stopId !in oppositeStopIds -> true
                        else -> false
                    }
                }
            }
        }
        return if (matched.isNotEmpty()) matched else choices
    }

    fun timestamp(value: String): Long? = runCatching {
        val text = value.trim()
        if (Regex("\\d{14}").matches(text))
            LocalDateTime.parse(text, DateTimeFormatter.ofPattern("yyyyMMddHHmmss")).toInstant(ZoneOffset.ofHours(9)).toEpochMilli()
        else runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrElse {
            LocalDateTime.parse(text.replace(' ', 'T')).toInstant(ZoneOffset.ofHours(9)).toEpochMilli()
        }
    }.getOrNull()
}
