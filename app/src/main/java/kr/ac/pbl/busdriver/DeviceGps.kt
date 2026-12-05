package kr.ac.pbl.busdriver

/** 기기(및 Fake GPS 모의 위치 앱) 좌표를 현재 노선 정류장 기준 VehiclePosition으로 변환합니다. */
object DeviceGps {
    const val JUMP_MATCH_METERS = 50.0
    const val ARRIVAL_ALERT_METERS = 20.0
    const val ARRIVED_METERS = 5.0

    fun resolvePosition(
        stops: List<Stop>,
        latitude: Double,
        longitude: Double,
        currentSequence: Int,
        initialized: Boolean,
        now: Long
    ): VehiclePosition? {
        if (stops.isEmpty() || !JinjuGps.coordinateValid(latitude, longitude)) return null
        val distances = stops.mapNotNull { stop ->
            val lat = stop.latitude ?: return@mapNotNull null
            val lon = stop.longitude ?: return@mapNotNull null
            stop.sequence to GpsProgress.distance(latitude, longitude, lat, lon)
        }
        if (distances.isEmpty()) return null

        val passedSequence = if (!initialized) {
            val nearest = distances.minByOrNull { it.second } ?: return null
            if (nearest.first > 0 && nearest.second > ARRIVED_METERS && nearest.second <= ARRIVAL_ALERT_METERS) {
                nearest.first - 1
            } else {
                nearest.first
            }
        } else {
            val base = currentSequence.coerceIn(0, stops.lastIndex)
            // Fake GPS 지도에서 앞쪽 정류장으로 건너뛰어 찍은 경우에도 자연스럽게 따라갑니다.
            val jumped = distances
                .filter { it.first > base + 1 && it.second <= JUMP_MATCH_METERS }
                .minByOrNull { it.second }
            when {
                jumped == null -> base
                jumped.second <= ARRIVED_METERS -> jumped.first
                else -> jumped.first - 1
            }
        }
        return VehiclePosition(latitude, longitude, now, passedSequence)
    }
}
