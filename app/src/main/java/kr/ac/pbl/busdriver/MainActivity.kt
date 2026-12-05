package kr.ac.pbl.busdriver

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors


class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("driver", MODE_PRIVATE) }
    private val locationManager by lazy { getSystemService(LOCATION_SERVICE) as LocationManager }
    private var api: Api? = null
    private var routeNumber = ""
    private var direction = "상행"
    private var selectedRouteId = ""
    private var vehicleId = ""
    private var snapshot: Snapshot? = null
    private val gps = GpsProgress()
    private val jinjuBus = JinjuBusApi(BuildConfig.JINJU_BUS_API_KEY)
    private var gpsInitialized = false
    private var stopCoordinatesReady = false
    private var permissionRequested = false
    private var latestLat: Double? = null
    private var latestLon: Double? = null
    private var latestLocationAt = 0L

    private lateinit var routeView: TextView
    private lateinit var statusView: TextView
    private lateinit var currentView: TextView
    private lateinit var nextView: TextView
    private lateinit var countsStopView: TextView
    private lateinit var boardingView: TextView
    private lateinit var alightingView: TextView
    private lateinit var timelineView: RouteTimeline

    private var arrivalCard: LinearLayout? = null
    private var arrivalOverlay: FrameLayout? = null
    private var arrivalName: TextView? = null
    private var arrivalDistance: TextView? = null
    private var arrivalBoarding: TextView? = null
    private var arrivalAlighting: TextView? = null
    private var arrivalPulse: android.animation.ObjectAnimator? = null
    private var lastPulsedArrival: String? = null
    private val expireGps = Runnable {
        gps.unavailable()
        updateStatusMessage()
        render()
    }
    private var current = 0
    private var phase = "READY"
    private var lastSuccess = "아직 없음"
    private var message = "노선 선택 필요"
    private var serverDelayNote: String? = null
    private var foreground = false
    private var busy = false
    private var generation = 0
    private var restorePending = true
    private var lastAdvance = 0L
    private var consecutiveServerFailures = 0
    private var dialog: AlertDialog? = null

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onDeviceLocation(location)
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val polling = Runnable {
        if (!foreground) return@Runnable
        refresh()
    }

    private fun scheduleNextPoll(delayMs: Long = GpsTiming.POLL_INTERVAL_MS) {
        handler.removeCallbacks(polling)
        if (foreground && !isDestroyed && selectedRouteId.isNotBlank() && vehicleId.isNotBlank()) {
            handler.postDelayed(polling, delayMs)
        }
    }

    private fun startDeviceGps() {
        if (!foreground || isDestroyed) return
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine) {
            if (!permissionRequested) {
                permissionRequested = true
                requestPermissions(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                    1001
                )
            }
            return
        }
        try {
            val gpsEnabled = runCatching { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
            if (gpsEnabled) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1000L,
                    0f,
                    gpsListener,
                    Looper.getMainLooper()
                )
                locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { onDeviceLocation(it) }
            }
            // 일부 모의 위치 앱이나 실내 환경 보조용으로 NETWORK_PROVIDER도 함께 수신합니다.
            val netEnabled = runCatching { locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
            if (netEnabled) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    2000L,
                    0f,
                    gpsListener,
                    Looper.getMainLooper()
                )
            }
            if (!gpsEnabled && !netEnabled) {
                Toast.makeText(this, "기기 위치(GPS)를 켜주세요.", Toast.LENGTH_LONG).show()
            }
        } catch (_: SecurityException) {
            Toast.makeText(this, "위치 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        ) {
            startDeviceGps()
        }
    }

    private fun onDeviceLocation(location: Location) {
        if (!foreground || isDestroyed) return
        if (!JinjuGps.coordinateValid(location.latitude, location.longitude)) return
        // GPS_PROVIDER(및 Fake GPS) 좌표를 우선하고, 최근 3초 내 GPS 수신 중이면 네트워크 위치는 무시합니다.
        val now = System.currentTimeMillis()
        if (location.provider == LocationManager.NETWORK_PROVIDER &&
            latestLat != null && now - latestLocationAt < 3000L
        ) return
        latestLat = location.latitude
        latestLon = location.longitude
        latestLocationAt = now
        applyDeviceGps(now)
    }

    private fun applyDeviceGps(now: Long = System.currentTimeMillis()) {
        val s = snapshot ?: return
        val lat = latestLat
        val lon = latestLon
        if (lat == null || lon == null || !GpsTiming.isFresh(latestLocationAt, now)) {
            gps.unavailable()
            updateStatusMessage()
            render()
            return
        }
        val position = DeviceGps.resolvePosition(s.stops, lat, lon, current, gpsInitialized, latestLocationAt)
        if (position == null) {
            gps.unavailable()
            updateStatusMessage()
            render()
            return
        }
        gps.update(s.stops, position, now)
        if (gps.live) {
            gpsInitialized = true
            current = gps.current
            phase = "RUNNING"
            handler.removeCallbacks(expireGps)
            handler.postDelayed(expireGps, GpsTiming.expiresIn(position.observedAt, now))
        }
        updateStatusMessage()
        persist()
        render()
    }

    private fun updateStatusMessage() {
        val s = snapshot ?: return
        val base = when {
            serverDelayNote != null -> serverDelayNote!!
            s.excludedCount > 0 -> "주의 · ${s.excludedCount}개 구간 제외"
            else -> "갱신 $lastSuccess"
        }
        val gpsNote = when {
            !stopCoordinatesReady -> "정류장 좌표 확인 필요"
            gps.live -> gps.distanceMeters?.let { "기기 GPS · 다음 약 ${kotlin.math.round(it).toInt()}m" } ?: "기기 GPS 연결"
            else -> "기기 GPS 대기"
        }
        message = "$base · $gpsNote"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        setContentView(R.layout.activity_main)
        routeView = findViewById(R.id.route)
        statusView = findViewById(R.id.status)
        currentView = findViewById(R.id.current)
        nextView = findViewById(R.id.next)
        countsStopView = findViewById(R.id.countsStop)
        boardingView = findViewById(R.id.boarding)
        alightingView = findViewById(R.id.alighting)
        timelineView = findViewById(R.id.timeline)
        scaleDashboard(findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0))
        findViewById<View>(R.id.title).setOnClickListener { settings() }
        routeView.setOnClickListener { controls() }
        findViewById<View>(R.id.stationCard).setOnClickListener { controls() }
        statusView.setOnClickListener { details() }
        createArrivalCard()
        render()
        handler.post { if (!isFinishing) settings() }
    }

    // 원본 665×483 화면의 공간/글자 비율을 가로 태블릿 크기에 맞춰 확장합니다.
    private fun scaleDashboard(root: View) {
        val config = resources.configuration
        val scale = minOf(config.screenWidthDp / 665f, config.screenHeightDp / 483f).coerceAtLeast(0.75f)
        fun resize(v: View) {
            v.layoutParams?.let { lp ->
                if (lp.width > 0) lp.width = (lp.width * scale).toInt()
                if (lp.height > 0) lp.height = (lp.height * scale).toInt()
                if (lp is android.view.ViewGroup.MarginLayoutParams) {
                    val start = lp.marginStart; val end = lp.marginEnd
                    lp.setMargins((lp.leftMargin * scale).toInt(), (lp.topMargin * scale).toInt(), (lp.rightMargin * scale).toInt(), (lp.bottomMargin * scale).toInt())
                    lp.marginStart = (start * scale).toInt()
                    lp.marginEnd = (end * scale).toInt()
                }
                v.layoutParams = lp
            }
            v.setPadding((v.paddingLeft * scale).toInt(), (v.paddingTop * scale).toInt(), (v.paddingRight * scale).toInt(), (v.paddingBottom * scale).toInt())
            if (v is TextView) v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, v.textSize * scale)
            if (v is RouteTimeline) v.designScale = scale
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) resize(v.getChildAt(i))
        }
        resize(root)
    }

    override fun onStart() {
        super.onStart(); foreground = true
        startDeviceGps()
        if (selectedRouteId.isNotBlank() && vehicleId.isNotBlank()) {
            handler.removeCallbacks(polling); handler.post(polling)
        }
    }

    override fun onStop() {
        foreground = false; generation++; handler.removeCallbacks(polling)
        runCatching { locationManager.removeUpdates(gpsListener) }
        handler.removeCallbacks(expireGps); gps.unavailable(); hideArrival()
        persist(); super.onStop()
    }

    override fun onDestroy() {
        arrivalPulse?.cancel(); dialog?.dismiss()
        worker.shutdownNow(); super.onDestroy()
    }

    private fun show(d: AlertDialog) { dialog?.dismiss(); dialog = d; d.show() }
    private fun clock() = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
    private fun stateKey(s: Snapshot): String {
        val identity = "${api?.baseUrl}|${routeNumber}|${direction}|${vehicleId}|${s.signature}"
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun persist() {
        val s = snapshot ?: return
        prefs.edit().putString("stateKey", stateKey(s)).putInt("current", current).putString("phase", phase).apply()
    }

    private fun accept(s: Snapshot, coordsReady: Boolean) {
        s.counts() // 검증이 끝난 전체 스냅샷만 교체합니다.
        if (snapshot?.signature != s.signature) {
            gps.reset(); gpsInitialized = false; current = 0; phase = "READY"
            if (restorePending && prefs.getString("stateKey", "") == stateKey(s)) {
                current = prefs.getInt("current", 0).coerceIn(s.stops.indices)
                phase = prefs.getString("phase", "READY").takeIf { it in listOf("READY", "RUNNING", "ENDED") } ?: "READY"
            }
            restorePending = false
        }
        snapshot = s
        stopCoordinatesReady = coordsReady
        lastSuccess = clock()
        consecutiveServerFailures = 0
        serverDelayNote = null
        applyDeviceGps()
    }

    private fun <T> background(job: () -> T, onError: ((Throwable) -> Unit)? = null, success: (T) -> Unit) {
        if (busy) return
        busy = true; val ticket = generation
        worker.execute {
            val result = runCatching(job)
            handler.post {
                busy = false
                if (ticket == generation && foreground && !isDestroyed) {
                    result.fold(success) { e ->
                        if (onError != null) {
                            onError(e)
                        } else {
                            message = when {
                                e is ApiError && e.status == 401 -> "서버가 로그인을 요구합니다. 노선 조회 API 적용을 확인하세요."
                                e is ApiError && e.status == 403 -> "접근 불가: ${e.message}"
                                else -> "갱신 실패 · 마지막 정상 $lastSuccess\n${e.message ?: "네트워크를 확인하세요."}"
                            }
                            if (e is ApiError && e.status in listOf(401, 403)) {
                                gps.unavailable(); handler.removeCallbacks(expireGps)
                                persist(); snapshot = null; restorePending = true
                            }
                            render()
                        }
                    }
                }
            }
        }
    }

    private fun refresh() {
        val client = api ?: return
        if (selectedRouteId.isBlank() || vehicleId.isBlank()) return
        val selectedNumber = routeNumber
        val selectedDirection = direction
        val route = selectedRouteId; val vehicle = vehicleId
        background(
            job = {
                val fresh = client.snapshot(selectedNumber, selectedDirection, route, vehicle)
                jinjuBus.attachStopCoordinates(fresh)
            },
            onError = { e ->
                if (snapshot == null || (e is ApiError && e.status in listOf(401, 403))) {
                    gps.unavailable(); handler.removeCallbacks(expireGps)
                    message = when {
                        e is ApiError && e.status == 401 -> "서버가 로그인을 요구합니다. 노선 조회 API 적용을 확인하세요."
                        e is ApiError && e.status == 403 -> "접근 불가: ${e.message}"
                        else -> "갱신 실패 · 마지막 정상 $lastSuccess\n${e.message ?: "네트워크를 확인하세요."}"
                    }
                    if (e is ApiError && e.status in listOf(401, 403)) {
                        persist(); snapshot = null; restorePending = true
                    }
                    render()
                } else {
                    // 일시적 서버 지연 시 기존 승하차 인원과 실시간 기기 GPS를 그대로 유지합니다.
                    consecutiveServerFailures++
                    if (consecutiveServerFailures >= 3) {
                        serverDelayNote = "인원 갱신 지연 · 마지막 정상 $lastSuccess"
                    }
                    updateStatusMessage()
                    render()
                }
                scheduleNextPoll()
            }
        ) { (enriched, coordsReady) ->
            accept(enriched, coordsReady)
            scheduleNextPoll()
        }
    }

    private fun render() {
        renderArrival()
        val s = snapshot
        routeView.text = s?.let { "${it.routeLabel} · ${it.direction}" } ?: "미선택"
        statusView.text = message.lineSequence().first()
        currentView.text = s?.stops?.getOrNull(current)?.name ?: "운행 준비"
        nextView.text = s?.stops?.getOrNull(current + 1)?.name ?: if (s != null) "종점" else "—"
        val counts = s?.counts()
        val service = gps.serviceSequence ?: current
        val serviceName = s?.stops?.getOrNull(service)?.name
        countsStopView.text = serviceName?.let { "$it · 승하차 인원" } ?: "승하차 인원"
        boardingView.text = counts?.boarding?.getOrNull(service)?.let { "${it}명" } ?: "—"
        alightingView.text = counts?.displayAlighting(service)?.let { "${it}명" } ?: "—"
        timelineView.updateState(s?.stops ?: emptyList(), current)
    }

    private fun createArrivalCard() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun color(value: String) = android.graphics.Color.parseColor(value)
        fun surface(fill: String, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(color(fill)); cornerRadius = dp(radius).toFloat()
        }
        fun label(size: Float, ink: String, bold: Boolean = false) = TextView(this).apply {
            textSize = size; setTextColor(color(ink)); includeFontPadding = false
            if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(color("#800B1220"))
            visibility = View.GONE
            isClickable = true
            elevation = dp(20).toFloat()
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(28), dp(32), dp(28))
            background = surface("#FFFFFF", 24)
            elevation = dp(12).toFloat()
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val header = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        header.addView(label(18f, "#2563EB", true).apply { text = "●  곧 도착" },
            LinearLayout.LayoutParams(0, -2, 1f))
        arrivalDistance = label(16f, "#475569", true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8)); background = surface("#F1F5F9", 10)
        }
        header.addView(arrivalDistance)
        card.addView(header)
        arrivalName = label(40f, "#0F172A", true).apply {
            maxLines = 2
            setAutoSizeTextTypeUniformWithConfiguration(26, 40, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        card.addView(arrivalName, LinearLayout.LayoutParams(-1, dp(100)).apply {
            topMargin = dp(12); bottomMargin = dp(20)
        })
        arrivalName?.gravity = android.view.Gravity.CENTER_VERTICAL
        val countsRow = LinearLayout(this)
        fun countTile(title: String, backgroundColor: String, ink: String): Pair<LinearLayout, TextView> {
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(16))
                background = surface(backgroundColor, 16)
            }
            tile.addView(label(17f, ink, true).apply { text = title })
            val value = label(34f, ink, true)
            tile.addView(value, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            return tile to value
        }
        val (boardingTile, boardingValue) = countTile("↑  승차", "#EFF6FF", "#1D4ED8")
        val (alightingTile, alightingValue) = countTile("↓  하차", "#FFF1F2", "#E11D48")
        arrivalBoarding = boardingValue; arrivalAlighting = alightingValue
        countsRow.addView(boardingTile, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        countsRow.addView(alightingTile, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        card.addView(countsRow)
        overlay.addView(card, FrameLayout.LayoutParams(
            minOf(dp(640), (resources.displayMetrics.widthPixels * 0.76f).toInt()),
            -2, android.view.Gravity.CENTER))
        findViewById<FrameLayout>(android.R.id.content).addView(overlay, FrameLayout.LayoutParams(-1, -1))
        arrivalOverlay = overlay; arrivalCard = card
    }

    private fun hideArrival() {
        arrivalPulse?.cancel(); arrivalPulse = null
        arrivalCard?.alpha = 1f
        arrivalOverlay?.visibility = View.GONE
    }

    private fun renderArrival() {
        val s = snapshot
        val target = gps.alertSequence
        if (!foreground || !gps.live || s == null || target == null || target !in s.stops.indices) {
            hideArrival(); return
        }
        val counts = s.counts()
        arrivalName?.text = s.stops[target].name
        arrivalDistance?.text = "약 ${kotlin.math.round(gps.distanceMeters ?: 20.0).toInt()}m"
        arrivalBoarding?.text = "${counts.boarding[target]}명"
        arrivalAlighting?.text = "${counts.displayAlighting(target) ?: 0}명"
        arrivalOverlay?.visibility = View.VISIBLE
        val key = "${s.signature}|$vehicleId|$target"
        if (lastPulsedArrival != key) {
            lastPulsedArrival = key
            arrivalPulse?.cancel()
            // Three gentle pulses on first arrival only, never on each refresh.
            arrivalPulse = android.animation.ObjectAnimator.ofFloat(arrivalCard, View.ALPHA, 1f, 0.58f, 1f).apply {
                duration = 1600
                repeatCount = 2
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                start()
            }
        }
    }

    private fun reset() {
        persist(); generation++; handler.removeCallbacks(polling)
        api = null; selectedRouteId = ""; vehicleId = ""; snapshot = null
        gps.reset(); gpsInitialized = false; stopCoordinatesReady = false
        lastPulsedArrival = null; handler.removeCallbacks(expireGps)
        current = 0; phase = "READY"; restorePending = true; lastSuccess = "아직 없음"
        consecutiveServerFailures = 0; serverDelayNote = null
        message = "노선 선택 필요"; render()
    }

    private fun settings() = routeDialog()

    private fun routeDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 16, 32, 0) }
        box.addView(TextView(this).apply { text = "운행 방향" })
        val directions = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val up = RadioButton(this).apply { id = View.generateViewId(); text = "상행" }
        val down = RadioButton(this).apply { id = View.generateViewId(); text = "하행" }
        directions.addView(up); directions.addView(down)
        directions.check(if (prefs.getString("direction", "상행") == "하행") down.id else up.id)
        box.addView(directions)
        val number = EditText(this).apply {
            hint = "노선번호 (예: 150, 150-1)"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setText(prefs.getString("routeNumber", "")); box.addView(this)
        }
        val d = AlertDialog.Builder(this).setTitle("운행 노선 선택").setView(box)
            .setPositiveButton("선택 완료", null).setNeutralButton("서버 설정") { _, _ -> serverDialog() }
            .setNegativeButton("닫기", null).create()
        show(d)
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val selectedNumber = number.text.toString().trim()
            if (!selectedNumber.matches(Regex("[0-9]{1,6}(-[0-9]{1,3})?"))) {
                number.error = "노선번호를 입력하세요. 예: 150 또는 150-1"; return@setOnClickListener
            }
            if (busy) { Toast.makeText(this, "조회가 끝난 뒤 다시 선택하세요.", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            reset(); routeNumber = selectedNumber
            direction = if (directions.checkedRadioButtonId == down.id) "하행" else "상행"
            prefs.edit().putString("routeNumber", routeNumber).putString("direction", direction).apply()
            api = Api(prefs.getString("url", "https://busgil.xyz")!!)
            message = "${routeNumber}번 $direction 조회 중…"; render(); d.dismiss(); loadRoutes()
        }
    }

    private fun loadRoutes() {
        val client = api ?: return
        background({ client.routes(routeNumber, direction) }) { choices ->
            if (choices.isEmpty()) { message = "해당 노선이 없습니다. 노선번호를 확인하세요."; render(); return@background }
            fun choose(choice: Api.Choice) { selectedRouteId = choice.id; loadVehicles() }
            if (choices.size == 1) choose(choices.first())
            else show(AlertDialog.Builder(this).setTitle("지원 노선 선택")
                .setItems(choices.map { it.label }.toTypedArray()) { _, i -> choose(choices[i]) }
                .setNegativeButton("취소") { _, _ -> reset() }.create())
        }
    }

    private fun loadVehicles() {
        val client = api ?: return
        val selectedNumber = routeNumber
        val selectedDirection = direction
        val route = selectedRouteId
        message = "운행 차량 조회 중…"; render()
        background({
            val all = client.vehicles(selectedNumber, selectedDirection, route)
            jinjuBus.filterVehicles(route, selectedDirection, all)
        }) { choices ->
            if (choices.isEmpty()) { message = "조회된 운행 차량이 없습니다. 잠시 후 노선을 다시 선택하세요."; render(); return@background }
            show(AlertDialog.Builder(this).setTitle("운행할 차량 선택 · $direction")
                .setItems(choices.map { it.label }.toTypedArray()) { _, i ->
                    vehicleId = choices[i].id
                    consecutiveServerFailures = 0; serverDelayNote = null
                    message = "예약 조회 중…"; render(); refresh()
                }.setNegativeButton("취소") { _, _ -> reset() }.create())
        }
    }

    private fun serverDialog() {
        val url = EditText(this).apply {
            hint = "서버 URL"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(prefs.getString("url", "https://busgil.xyz"))
        }
        val d = AlertDialog.Builder(this).setTitle("서버 연결 설정").setView(url)
            .setPositiveButton("저장", null).setNegativeButton("취소") { _, _ -> routeDialog() }.create()
        show(d)
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val base = url.text.toString().trim().trimEnd('/')
            val valid = runCatching {
                val u = URI(base)
                require(u.scheme in listOf("http", "https") && !u.host.isNullOrBlank() && u.rawUserInfo == null && u.query == null && u.fragment == null && u.path.isNullOrEmpty())
                require(BuildConfig.DEBUG || u.scheme == "https")
            }.isSuccess
            if (!valid) { url.error = "올바른 서버 주소를 입력하세요."; return@setOnClickListener }
            reset(); prefs.edit().putString("url", base).apply(); d.dismiss(); routeDialog()
        }
    }

    private fun controls() {
        val s = snapshot ?: run { settings(); return }
        if (gps.live) {
            show(AlertDialog.Builder(this).setTitle("${s.routeLabel} · ${s.direction} · $vehicleId · 기기 GPS")
                .setItems(arrayOf("현재 GPS 위치 다시 잡기", "정류장별 예약 보기")) { _, which ->
                    when (which) {
                        0 -> { gps.reset(); gpsInitialized = false; lastPulsedArrival = null; applyDeviceGps() }
                        1 -> details()
                    }
                }.setNegativeButton("닫기", null).create())
            return
        }
        val state = when (phase) { "RUNNING" -> "운행중"; "ENDED" -> "종료"; else -> "미시작" }
        val items = mutableListOf("운행 시작 / 처음부터", "다음 정류장으로 진행", "운행 종료", "정류장별 예약 보기")
        show(AlertDialog.Builder(this).setTitle("${s.routeLabel} · ${s.direction} · $vehicleId · $state")
            .setItems(items.toTypedArray()) { _, which -> when (which) {
                0 -> show(AlertDialog.Builder(this).setTitle("운행을 시작할까요?").setMessage("첫 정류장부터 수동 진행합니다. 실제 예약 상태는 변경하지 않습니다.")
                    .setPositiveButton("시작") { _, _ -> gps.reset(); gpsInitialized = false; current = 0; phase = "RUNNING"; persist(); render() }.setNegativeButton("취소", null).create())
                1 -> {
                    val now = SystemClock.elapsedRealtime()
                    if (phase != "RUNNING") Toast.makeText(this, "먼저 운행을 시작하세요.", Toast.LENGTH_SHORT).show()
                    else if (current >= s.stops.lastIndex) Toast.makeText(this, "종점입니다. 운행을 종료하세요.", Toast.LENGTH_SHORT).show()
                    else if (now - lastAdvance > 800) { gps.reset(); gpsInitialized = false; current++; lastAdvance = now; persist(); render() }
                }
                2 -> { gps.reset(); gpsInitialized = false; phase = "ENDED"; persist(); render(); Toast.makeText(this, "로컬 운행 종료", Toast.LENGTH_SHORT).show() }
                3 -> details()
            } }.setNegativeButton("닫기", null).create())
    }

    private fun details() {
        val s = snapshot; val c = s?.counts()
        val rows = s?.stops?.joinToString("\n") { "${it.sequence + 1}. ${it.name}   승차 ${c!!.boarding[it.sequence]} · 하차 예정 ${c.displayAlighting(it.sequence) ?: 0}" } ?: "정상 조회 데이터가 없습니다."
        val coordsInfo = if (latestLat != null && latestLon != null) {
            String.format(Locale.US, "\n기기 GPS: %.6f, %.6f", latestLat, latestLon)
        } else ""
        show(AlertDialog.Builder(this).setTitle("예약·갱신 정보")
            .setMessage("차량: $vehicleId\n$message$coordsInfo\n마지막 정상 조회: $lastSuccess\n제외 구간: ${s?.excludedCount ?: "미확인"}\n\n$rows\n\n승차는 노선·방향별 대기 인원입니다. 하차는 선택 차량에서 탑승 확인된 승객의 예정 하차 인원이며, 목적지를 변경하면 새 정류장에 반영됩니다.")
            .setPositiveButton("닫기", null).setNeutralButton("다시 조회") { _, _ -> refresh() }.create())
    }
}
