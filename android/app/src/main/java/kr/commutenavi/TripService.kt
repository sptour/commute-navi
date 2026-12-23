package kr.commutenavi

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.location.LocationListener
import android.location.LocationManager
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * 운행 중 위치를 보며
 *  - 내비 위에 작은 창으로 다음 정류장 이름·시간·남은 거리 표시
 *  - 구간 끝 정류장에 도착하면 다음 구간 길찾기를 자동으로 띄움
 */
class TripService : Service(), LocationListener {
    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ARRIVE_M = 150.0      // 정류장 도착으로 보는 거리
        const val LEG_END_M = 300.0     // 구간 끝 정류장은 넓게 (위치가 조금 어긋나도 다음 구간을 놓치지 않게)
        const val CH = "trip"
        const val OPEN_DELAY_MS = 800L          // 구간 도착 후 카카오맵을 다시 열 때까지
        const val END_CONFIRM_MS = 6000L        // "종료할까요?"에 답이 없으면 원래 작은 창으로 돌아감
        const val END_GUARD_MS = 700L           // 종료하기를 연달아 두 번 눌러 바로 종료되는 것 방지
        const val GUIDE_AFTER_OPEN_MS = 4500L   // 카카오맵 로딩 화면이 지나 길찾기 화면이 나온 뒤 안내를 띄움
        const val START_FIX_MS = 8000L          // 운행 시작 때 위치를 기다리는 최대 시간 (못 잡으면 1번 출발로 그냥 엶)
        const val START_FIX_ACC_M = 100f        // 이보다 정확한 위치면 더 기다리지 않음
        const val PREFS = "trip"                // 마지막으로 종료한 운행 (화면을 1구간으로 되돌리는 데 씀)
        @Volatile var running = false
        @Volatile var routeId = ""
        @Volatile var seg = 0
    }

    private var trip: Trip? = null
    private var nextIdx = 1              // 다음에 도착할 정류장
    private var atIdx = -1               // 지금 정차 중인 정류장 (없으면 -1). 떠나면 다음 정류장으로 바뀜
    private var legEnd = 0               // 지금 카카오맵 길찾기의 목적지 정류장
    private var lastLoc: Location? = null
    private var atMin = Double.MAX_VALUE   // 정차 중 정류장에 가장 가까웠던 거리
    private var flashedFor = -1            // 빨간 깜빡임을 이미 띄운 정류장
    private var slowMs = 0L                // 정류장 반경 안에서 멈춰(거의 안 움직여) 있던 누적 시간
    private var lastFixAt = 0L
    private var gpsAt = 0L                 // 마지막으로 GPS 위치를 받은 시각 (작은 창에 GPS 상태 표시)
    private var gpsAcc = -1f
    private var dwelled = false            // 실제로 정류장에 정차했는지 (정차한 뒤 떠날 때만 깜빡임)
    private lateinit var wm: WindowManager
    private var bubble: LinearLayout? = null
    private var line1: TextView? = null
    private var line2: TextView? = null
    private var timeTv: TextView? = null
    private var actions: View? = null        // 작은 창 평소 버튼 (다시 안내, 종료하기)
    private var endAsk: View? = null         // 종료하기를 누르면 버튼 자리에 나오는 확인
    private var endAskedAt = 0L
    private val endAskTimeout = Runnable { hideEndAsk() }
    private val autoFinish = Runnable { endTrip() }   // 종점 도착 후 자동 종료
    private var atRadius = ARRIVE_M          // 지금 정차 중인 정류장의 도착 반경
    private var banner: TextView? = null
    private var guide: View? = null          // 빨간 "안내 시작을 눌러 주세요" 안내 (출발하거나 누르면 닫힘)
    private var hintBox: View? = null        // 카카오맵 [안내 시작] 버튼 자리 깜빡이는 네모
    private var guideAnchor: Location? = null
    private var guideOpen = false
    private var hintAnim: android.animation.ObjectAnimator? = null
    private var pendingGuide: Runnable? = null   // 카카오맵이 뜬 뒤에 띄울 안내
    private var pendingStart: Runnable? = null   // 운행 시작: 위치를 기다리는 중 (시간이 다 되면 그냥 카카오맵을 엶)
    private var startFix: Location? = null       // 기다리는 동안 받은 가장 정확한 위치
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var focusReq: AudioFocusRequest? = null
    private val speechAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val ui = Handler(Looper.getMainLooper())
    // 위치가 한동안 안 들어와도 작은 창의 GPS 상태를 새로 고침
    private val tick = object : Runnable {
        override fun run() { if (running) { update(lastLoc); ui.postDelayed(this, 10_000) } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH, "운행 안내", NotificationManager.IMPORTANCE_LOW))
        tts = TextToSpeech(this) init@{ st ->
            val t = tts ?: return@init
            if (st != TextToSpeech.SUCCESS) return@init
            val r = t.setLanguage(java.util.Locale.KOREAN)
            ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            t.setAudioAttributes(speechAttrs)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { releaseFocus() }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { releaseFocus() }
                override fun onError(id: String?, code: Int) { releaseFocus() }
            })
        }
    }

    /** 일찍 출발 음성: 한 번만, 짧게. 말하는 동안 카카오맵 소리는 잠깐 작아짐(덕킹) */
    private fun speakEarly(time: String) {
        val t = trip ?: return
        val engine = tts ?: return
        if (!t.voiceOn || t.voiceVol <= 0 || !ttsReady) return
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(time.trim()) ?: return
        val c = java.util.Calendar.getInstance()
        val now = c.timeInMillis
        c.set(java.util.Calendar.HOUR_OF_DAY, m.groupValues[1].toInt()); c.set(java.util.Calendar.MINUTE, m.groupValues[2].toInt())
        c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
        val min = Math.ceil((c.timeInMillis - now) / 60_000.0).toInt().coerceAtLeast(1)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        releaseFocus()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttrs).build()
        focusReq = req
        am.requestAudioFocus(req)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, t.voiceVol / 100f) }
        engine.speak("출발 시간 ${min}분 전입니다", TextToSpeech.QUEUE_FLUSH, params, "early")
    }

    private fun releaseFocus() {
        val r = focusReq ?: return
        focusReq = null
        (getSystemService(AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(r)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { endTrip(); return START_NOT_STICKY }
        val json = intent?.getStringExtra("route") ?: return START_NOT_STICKY
        val t = try { Trip(json) } catch (e: Exception) {
            Toast.makeText(this, "노선 정보를 읽지 못했습니다.", Toast.LENGTH_LONG).show(); return START_NOT_STICKY
        }
        if (t.segments.isEmpty()) return START_NOT_STICKY
        trip = t
        seg = intent.getIntExtra("seg", 0).coerceIn(0, t.segments.size - 1)
        routeId = t.routeId
        // 1구간은 출발지(1번)부터: 1번에 도착→"정차 중 1."→떠날 때 출발시간 전이면 깜빡임·음성
        nextIdx = if (seg == 0) 0 else t.segments[seg].first + 1
        atIdx = -1
        legEnd = t.segments[seg].last
        running = true
        ui.removeCallbacks(autoFinish)   // 앞 운행의 종점 자동 종료가 새 운행을 끄지 않게
        hideEndAsk()

        val n = notification("운행 시작: ${t.name}")
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(1, n)
        startLocation()
        showBubble()
        update(null)
        ui.removeCallbacks(tick); ui.postDelayed(tick, 10_000)
        // 기사가 직접 노선을 눌러 시작했으므로 1구간은 빨간 안내·깜빡이 없이 카카오맵만 엶
        if (seg == 0) {
            cancelPendingGuide(); cancelPendingStart(); hideGuide()
            // 출발지(1번) 밖(차고지, 인근 대기)에서 시작하면 한 칸 밀기: 지금 위치 출발 → 1~5번 경유 → 6번 도착.
            // 다음 구간부터는 6번 출발로 7개씩 (구간 끝 legEnd 기준으로 이어지므로 자동으로 한 칸씩 당겨짐)
            // 새로 설치한 폰처럼 최근 위치가 없으면 잠깐 기다렸다가 엶
            val here = lastKnown()
            if (here != null || !locationOn()) openFirstLeg(t, here) else waitForStartFix(t)
        }
        else openThenGuide(t.kakaoMapUri(seg), "${t.name}\n${seg + 1}구간 안내")
        return START_STICKY
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TripService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_bus).setContentTitle("통근버스 운행 중").setContentText(text)
            .setOngoing(true).setContentIntent(open)
            .addAction(0, "운행 종료", stop).build()
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: Exception) { }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this, Looper.getMainLooper())
        } catch (e: Exception) { }
    }

    override fun onLocationChanged(loc: Location) {
        val t = trip ?: return
        onStartFix(t, loc)
        // 부정확한 위치(통신망 위치, 오차 50m 넘음)는 정류장 판단에 쓰지 않음: 위치가 튀어서 잘못 깜빡이던 문제
        val isGps = loc.provider == LocationManager.GPS_PROVIDER
        if (isGps) { gpsAt = System.currentTimeMillis(); gpsAcc = if (loc.hasAccuracy()) loc.accuracy else -1f }
        if (!isGps || (loc.hasAccuracy() && loc.accuracy > 50f)) {
            if (lastLoc == null) lastLoc = loc
            // 그래도 구간 끝 정류장(반경 300m)은 오차 100m 이내 위치로도 도착 처리: 다음 구간을 놓치지 않게
            val e = t.stops.getOrNull(legEnd)
            if (atIdx < 0 && e != null && !e.lat.isNaN() && legEnd >= nextIdx && (!loc.hasAccuracy() || loc.accuracy <= 100f) &&
                distM(loc.latitude, loc.longitude, e.lat, e.lng) <= LEG_END_M) {
                lastLoc = loc; arrive(t, legEnd, LEG_END_M, loc)
            } else update(lastLoc)
            return
        }
        // 빨간 안내: 안내를 띄운 곳에서 50m 넘게 움직이면(출발하면) 닫음
        if (guideOpen) {
            val a = guideAnchor
            if (a == null) guideAnchor = loc
            else if (distM(loc.latitude, loc.longitude, a.latitude, a.longitude) > 50) hideGuide()
        }
        val now = loc.time.takeIf { it > 0 } ?: System.currentTimeMillis()
        val dt = if (lastFixAt > 0) (now - lastFixAt).coerceIn(0, 10_000) else 0L
        lastFixAt = now
        lastLoc = loc
        if (atIdx >= 0) {
            val s = t.stops[atIdx]
            val d = distM(loc.latitude, loc.longitude, s.lat, s.lng)
            if (d < atMin) atMin = d
            // 정차 판단: 반경 안에서 시속 5km 미만으로 8초 넘게 있으면 "정차함"
            val slow = loc.hasSpeed() && loc.speed < 1.4f
            if (slow && d <= ARRIVE_M) slowMs += dt
            if (slowMs >= 8_000) dwelled = true
            // 빨간 깜빡임은 빨리: 정류장에 가장 가까웠던 곳에서 40m 넘게 멀어지고(정류장에서 50m 이상) 시속 7km 넘게 움직이면, 출발시간 전일 때 (소리 없음)
            // 다가가는 중에는 거리가 줄기만 하므로 뜨지 않음
            val moving = loc.hasSpeed() && loc.speed > 2f
            if (flashedFor != atIdx && moving && d > 50 && d > atMin + 40 && isBeforeSchedule(timeOf(t, atIdx))) {
                flashedFor = atIdx; flashEarly(timeOf(t, atIdx))
            }
            // 출발 판단: 정류장에서 (도착 반경 + 30m) 벗어남, 또는 바로 다음 정류장이 붙어 있어 그쪽 반경에 들어감
            val n = atIdx + 1
            val nearNext = n < t.stops.size && !t.stops[n].lat.isNaN() && d > 60 &&
                distM(loc.latitude, loc.longitude, t.stops[n].lat, t.stops[n].lng).let { it <= (if (n == legEnd) LEG_END_M else ARRIVE_M) && it < d }
            if (d > atRadius + 30 || nearNext) {
                // 정류장 지역에 들어왔다가 벗어날 때 출발시간 전이면 빨간 깜빡임 (소리 없음). 앞차 때문에 서 있었는지는 따지지 않음
                if (flashedFor != atIdx && isBeforeSchedule(timeOf(t, atIdx))) { flashedFor = atIdx; flashEarly(timeOf(t, atIdx)) }
                nextIdx = atIdx + 1; atIdx = -1
                if (!nearNext) { update(loc); return }
            } else { update(loc); return }
        }
        // 순서대로: 아직 안 지난 정류장 중 반경 안에 든 가장 앞 정류장 (가까운 정류장, 같은 정류장 두 번도 순서대로)
        var reached = -1
        for (i in nextIdx..legEnd) {
            val s = t.stops[i]
            val r = if (i == legEnd) LEG_END_M else ARRIVE_M
            if (!s.lat.isNaN() && distM(loc.latitude, loc.longitude, s.lat, s.lng) <= r) { reached = i; atRadius = r; break }
        }
        if (reached >= 0) { arrive(t, reached, atRadius, loc); return }
        update(loc)
    }

    /** 정류장 도착 처리. 운행이 끝나면 true */
    private fun arrive(t: Trip, reached: Int, radius: Double, loc: Location): Boolean {
        atIdx = reached; atRadius = radius; atMin = Double.MAX_VALUE; slowMs = 0L; dwelled = false
        if (reached == t.stops.size - 1) {
            showBanner("🏁 종점 도착: ${t.stops[reached].name}\n운행을 종료합니다")
            ui.postDelayed(autoFinish, 8000)
            return true
        }
        if (reached == legEnd) {
            // 다음 구간: 이 정류장에서 출발해 경유지 maxVia개 + 목적지
            val from = legEnd
            legEnd = minOf(from + t.maxVia + 1, t.stops.size - 1)
            seg += 1
            val s0 = t.stops[from]
            openThenGuide(t.kakaoMapUri(s0.lat, s0.lng, from + 1, legEnd), "구간 도착\n${seg + 1}구간 안내")
        }
        update(loc)
        return false
    }

    /** "06:15" 같은 출발시간보다 지금이 30초 넘게 이른지 */
    private fun isBeforeSchedule(time: String): Boolean {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(time.trim()) ?: return false
        val c = java.util.Calendar.getInstance()
        val now = c.timeInMillis
        c.set(java.util.Calendar.HOUR_OF_DAY, m.groupValues[1].toInt()); c.set(java.util.Calendar.MINUTE, m.groupValues[2].toInt())
        c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
        val diff = c.timeInMillis - now
        return diff > 30_000 && diff < 3 * 3600_000
    }

    /** 화면 전체 빨간 깜빡임 4초 (터치는 그대로 됨) */
    private fun flashEarly(time: String) {
        ui.post {
            speakEarly(time)
            if (!Settings.canDrawOverlays(this)) { Toast.makeText(this, "⚠ 출발시간($time) 전입니다", Toast.LENGTH_LONG).show(); return@post }
            val dp = resources.displayMetrics.density
            val frame = android.widget.FrameLayout(this).apply {
                background = GradientDrawable().apply { setColor(0x40FF0000); setStroke((18 * dp).toInt(), 0xE6FF1E1E.toInt()) }
            }
            val tv = TextView(this).apply {
                text = "⚠ 출발시간 전입니다\n출발 $time"; setTextColor(Color.WHITE); textSize = 26f; typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
                background = GradientDrawable().apply { setColor(0xF2DC2626.toInt()); cornerRadius = 16 * dp }
            }
            frame.addView(tv, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)
            try { wm.addView(frame, lp) } catch (e: Exception) { return@post }
            android.animation.ObjectAnimator.ofFloat(frame, "alpha", 1f, 0.15f).apply {
                duration = 350; repeatCount = 9; repeatMode = android.animation.ValueAnimator.REVERSE; start()
            }
            ui.postDelayed({ try { wm.removeView(frame) } catch (_: Exception) {} }, 4000)
        }
    }

    /** 최근 10분 안의 마지막 위치 (운행 시작 직후라 새 위치가 아직 없을 때) */
    private fun lastKnown(): Location? {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val ls = try { listOfNotNull(lm.getLastKnownLocation(LocationManager.GPS_PROVIDER), lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)) }
            catch (e: SecurityException) { emptyList() }
        return ls.filter { System.currentTimeMillis() - it.time < 10 * 60_000 }.maxByOrNull { it.time }
    }

    private fun locationOn(): Boolean {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .any { try { lm.isProviderEnabled(it) } catch (e: Exception) { false } }
    }

    /** 1구간 카카오맵 열기. 위치를 모르면(null) 1번 출발로 엶 */
    private fun openFirstLeg(t: Trip, here: Location?) {
        val s0 = t.stops[0]
        if (here != null && !s0.lat.isNaN() && distM(here.latitude, here.longitude, s0.lat, s0.lng) > ARRIVE_M) {
            legEnd = minOf(t.maxVia, t.stops.size - 1)
            openUri(t.kakaoMapUri(here.latitude, here.longitude, 0, legEnd))
        } else openRoute(0)
    }

    private fun waitForStartFix(t: Trip) {
        Toast.makeText(this, "지금 위치를 찾고 있습니다. 잠시만 기다려 주세요.", Toast.LENGTH_LONG).show()
        val r = Runnable { val best = startFix; cancelPendingStart(); if (running) openFirstLeg(t, best) }
        pendingStart = r
        ui.postDelayed(r, START_FIX_MS)
    }

    /** 시작 위치를 기다리는 중에 들어온 위치: 충분히 정확하면 바로 열고, 아니면 가장 나은 것을 기억 */
    private fun onStartFix(t: Trip, loc: Location) {
        if (pendingStart == null) return
        if (!loc.hasAccuracy() || loc.accuracy <= START_FIX_ACC_M) { cancelPendingStart(); openFirstLeg(t, loc); return }
        if (startFix.let { it == null || loc.accuracy < it.accuracy }) startFix = loc
    }

    private fun cancelPendingStart() { pendingStart?.let { ui.removeCallbacks(it) }; pendingStart = null; startFix = null }

    private fun openRoute(s: Int) { trip?.let { openUri(it.kakaoMapUri(s)) } }

    /** 여기서 다시 안내: 지나간 정류장은 빼고 지금 위치에서 남은 정류장으로 카카오맵을 다시 염 */
    private fun rerouteHere() {
        val t = trip ?: return
        val from = if (atIdx >= 0) atIdx + 1 else nextIdx
        if (from > t.stops.size - 1) { Toast.makeText(this, "남은 정류장이 없습니다.", Toast.LENGTH_SHORT).show(); return }
        val loc = lastLoc ?: (getSystemService(LOCATION_SERVICE) as LocationManager).let {
            try { it.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: it.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }
            catch (e: SecurityException) { null }
        }
        if (loc == null) { Toast.makeText(this, "현재 위치를 아직 못 찾았습니다. 잠시 후 다시 눌러 주세요.", Toast.LENGTH_LONG).show(); return }
        legEnd = minOf(from + t.maxVia, t.stops.size - 1)   // 지금 위치가 출발점이라 경유지 maxVia개 + 목적지
        openThenGuide(t.kakaoMapUri(loc.latitude, loc.longitude, from, legEnd), "${from + 1}번 정류장부터\n다시 안내")
    }

    /** 카카오맵을 먼저 다시 열고, 첫 화면(로딩)이 지나 길찾기 화면이 나온 뒤에 빨간 안내·깜빡이를 띄움 */
    private fun openThenGuide(uri: android.net.Uri, title: String) {
        cancelPendingGuide(); cancelPendingStart(); hideGuide()
        ui.postDelayed({ if (running) openUri(uri) }, OPEN_DELAY_MS)
        val r = Runnable { pendingGuide = null; if (running) showGuide(title) }
        pendingGuide = r
        ui.postDelayed(r, OPEN_DELAY_MS + GUIDE_AFTER_OPEN_MS)
    }

    private fun cancelPendingGuide() { pendingGuide?.let { ui.removeCallbacks(it) }; pendingGuide = null }

    private fun openUri(uri: android.net.Uri) {
        try {
            // 안내 중인 카카오맵이 새 경로를 무시하지 않도록 기존 화면을 정리하고 새로 엶
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "카카오맵 앱을 설치해 주세요.", Toast.LENGTH_LONG).show()
        }
    }

    private fun update(loc: Location?) {
        val t = trip ?: return
        val stopped = atIdx >= 0
        val i = (if (stopped) atIdx else nextIdx).coerceAtMost(t.stops.size - 1)
        val s = t.stops[i]
        val dist = if (!stopped && loc != null && !s.lat.isNaN()) distM(loc.latitude, loc.longitude, s.lat, s.lng) else -1.0
        val d = when { dist < 0 -> ""; dist >= 1000 -> " · %.1fkm".format(dist / 1000); else -> " · ${dist.toInt()}m" }
        line1?.text = "${if (stopped) "정차 중" else "다음"} ${i + 1}. ${s.name}"
        val tm = timeOf(t, i)
        timeTv?.text = if (tm.isNotBlank()) "출발 $tm" else ""
        timeTv?.visibility = if (tm.isNotBlank()) View.VISIBLE else View.GONE
        val lost = gpsAt == 0L || System.currentTimeMillis() - gpsAt > 30_000
        val left = when {
            stopped -> "정차 중"
            lost -> "⚠ GPS 신호 없음"
            d.isNotEmpty() -> "다음 정류장까지 ${d.removePrefix(" · ")}"
            else -> "위치 찾는 중"
        }
        line2?.text = "$left · 남은 ${t.stops.size - i}곳"
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(1, notification("${if (stopped) "정차 중" else "다음"} ${s.name} $tm"))
    }

    /** 정류장 출발시간 (비어 있으면 퇴근 노선처럼 이름만, 깜빡임 없음) */
    private fun timeOf(t: Trip, i: Int): String = t.stops[i].time

    // ===== 내비 위 작은 창 =====
    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null || !Settings.canDrawOverlays(this)) return
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xF21D4ED8.toInt()); cornerRadius = 14 * dp; setStroke((2 * dp).toInt(), 0xFF93C5FD.toInt()) }
        }
        line1 = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; maxLines = 1 }
        timeTv = TextView(this).apply { setTextColor(0xFFFDE047.toInt()); textSize = 26f; typeface = Typeface.DEFAULT_BOLD; setShadowLayer(3f, 0f, 1f, 0x80000000.toInt()) }
        line2 = TextView(this).apply { setTextColor(0xFFDBEAFE.toInt()); textSize = 13f }
        val again = TextView(this).apply {
            text = "↻ 여기서 다시 안내"; setTextColor(0xFF1D4ED8.toInt()); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = 10 * dp }
            setOnClickListener { rerouteHere() }
        }
        val end = TextView(this).apply {
            text = "■ 종료하기"; setTextColor(0xFFDBEAFE.toInt()); textSize = 13f
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply { setColor(0x00000000); cornerRadius = 10 * dp; setStroke((1 * dp).toInt(), 0xFF93C5FD.toInt()) }
            setOnClickListener { showEndAsk() }
        }
        fun fullWidth(top: Int) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = (top * dp).toInt() }
        val normal = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(again, fullWidth(6)); addView(end, fullWidth(8))
        }
        val ask = endAskView(dp)
        actions = normal; endAsk = ask
        box.addView(line1); box.addView(timeTv); box.addView(line2)
        box.addView(normal, fullWidth(0)); box.addView(ask, fullWidth(6))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = (8 * dp).toInt(); y = (70 * dp).toInt() }
        // 끌어서 옮기기, 짧게 누르면 앱 열기
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        box.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - tx; val dy = e.rawY - ty
                    if (Math.abs(dx) + Math.abs(dy) > 12 * dp) moved = true
                    lp.x = sx + dx.toInt(); lp.y = sy + dy.toInt(); wm.updateViewLayout(v, lp)
                }
                MotionEvent.ACTION_UP -> if (!moved) startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            true
        }
        wm.addView(box, lp)
        bubble = box
    }

    /** 작은 창 안의 종료 확인: "운행을 종료할까요?" [계속 운행] [종료] */
    private fun endAskView(dp: Float): View {
        fun button(label: String, fg: Int, bg: Int, onClick: () -> Unit) = TextView(this).apply {
            text = label; setTextColor(fg); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; maxLines = 1
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            background = GradientDrawable().apply { setColor(bg); cornerRadius = 10 * dp }
            setOnClickListener { onClick() }
        }
        fun half(left: Int) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { leftMargin = (left * dp).toInt() }
        val row = LinearLayout(this).apply {
            addView(button("계속 운행", 0xFF1D4ED8.toInt(), Color.WHITE) { hideEndAsk() }, half(0))
            addView(button("종료", Color.WHITE, 0xFFDC2626.toInt()) { confirmEnd() }, half(10))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            addView(TextView(this@TripService).apply {
                text = "운행을 종료할까요?"; setTextColor(0xFFFDE047.toInt()); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding(0, 0, 0, (8 * dp).toInt())
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun showEndAsk() {
        endAskedAt = SystemClock.elapsedRealtime()
        actions?.visibility = View.GONE; endAsk?.visibility = View.VISIBLE
        ui.removeCallbacks(endAskTimeout); ui.postDelayed(endAskTimeout, END_CONFIRM_MS)
    }

    private fun hideEndAsk() {
        ui.removeCallbacks(endAskTimeout)
        endAsk?.visibility = View.GONE; actions?.visibility = View.VISIBLE
    }

    private fun confirmEnd() {
        if (SystemClock.elapsedRealtime() - endAskedAt < END_GUARD_MS) return
        finish()
        // 카카오맵 길안내는 다른 앱이라 여기서 끌 수 없음
        Toast.makeText(this, "운행을 종료했습니다.\n카카오맵 안내는 카카오맵에서 꺼 주세요.", Toast.LENGTH_LONG).show()
    }

    private fun showBanner(text: String) {
        ui.post {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            if (!Settings.canDrawOverlays(this)) return@post
            banner?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            val dp = resources.displayMetrics.density
            val tv = TextView(this).apply {
                this.text = text; setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding((20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt())
                background = GradientDrawable().apply { setColor(0xFFDC2626.toInt()); cornerRadius = 18 * dp; setStroke((4 * dp).toInt(), Color.WHITE) }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER; horizontalMargin = 0.05f }
            wm.addView(tv, lp); banner = tv
            ui.postDelayed({ try { wm.removeView(tv) } catch (_: Exception) {}; if (banner === tv) banner = null }, 6000)
        }
    }

    /** 빨간 큰 안내 + [안내 시작] 자리 깜빡이는 네모. 버스가 50m 넘게 움직이거나 안내를 누르면 닫힘 */
    private fun showGuide(title: String) {
        val t = trip ?: return
        ui.post {
            hideGuideViews()
            if (!Settings.canDrawOverlays(this)) { Toast.makeText(this, "카카오맵에서 [안내 시작]을 눌러 주세요", Toast.LENGTH_LONG).show(); return@post }
            val dp = resources.displayMetrics.density
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding((18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt(), (16 * dp).toInt())
                background = GradientDrawable().apply { setColor(0xF2DC2626.toInt()); cornerRadius = 18 * dp; setStroke((4 * dp).toInt(), 0xFFFDE047.toInt()) }
            }
            box.addView(TextView(this).apply {
                text = title; setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            })
            box.addView(TextView(this).apply {
                text = "▼ 아래 [안내 시작] 버튼을\n눌러 주세요 ▼"; setTextColor(0xFFFDE047.toInt()); textSize = 26f
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, (8 * dp).toInt(), 0, 0)
            })
            box.addView(TextView(this).apply {
                text = "(이 안내를 누르면 닫힙니다)"; setTextColor(0xFFFEE2E2.toInt()); textSize = 13f; gravity = Gravity.CENTER
                setPadding(0, (6 * dp).toInt(), 0, 0)
            })
            box.setOnClickListener { hideGuide() }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER; horizontalMargin = 0.05f; y = -(40 * dp).toInt() }
            try { wm.addView(box, lp); guide = box } catch (e: Exception) { }
            if (t.hintOn) {
                val dm = resources.displayMetrics
                var sw = dm.widthPixels; var sh = dm.heightPixels
                if (Build.VERSION.SDK_INT >= 30) wm.maximumWindowMetrics.bounds.let { sw = it.width(); sh = it.height() }
                val w = (sw * t.hintW / 100).toInt().coerceAtLeast((40 * dp).toInt())
                val h = (sh * t.hintH / 100).toInt().coerceAtLeast((30 * dp).toInt())
                val frame = View(this).apply {
                    background = GradientDrawable().apply { setColor(0x00000000); cornerRadius = 10 * dp; setStroke((6 * dp).toInt(), 0xFFFF1E1E.toInt()) }
                }
                val flp = WindowManager.LayoutParams(w, h, overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = (sw * t.hintX / 100).toInt() - w / 2; y = (sh * t.hintY / 100).toInt() - h / 2
                    if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                try {
                    wm.addView(frame, flp); hintBox = frame
                    hintAnim = android.animation.ObjectAnimator.ofFloat(frame, "alpha", 1f, 0f).apply {
                        duration = 450; repeatCount = android.animation.ValueAnimator.INFINITE
                        repeatMode = android.animation.ValueAnimator.REVERSE; start()
                    }
                } catch (e: Exception) { }
            }
            guideAnchor = null; guideOpen = true
        }
    }

    private fun hideGuideViews() {
        guide?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        hintAnim?.cancel(); hintAnim = null
        hintBox?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        guide = null; hintBox = null
    }

    private fun hideGuide() { ui.post { guideOpen = false; guideAnchor = null; hideGuideViews() } }

    /** 기사가 종료했거나 종점에 도착해 운행이 끝남. 폰이 앱을 강제로 닫은 경우는 남기지 않아 하던 구간부터 이어 갈 수 있음 */
    private fun endTrip() {
        if (running) getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString("endedRoute", routeId).putLong("endedAt", System.currentTimeMillis()).apply()
        finish()
    }

    private fun finish() {
        running = false
        ui.removeCallbacks(tick); ui.removeCallbacks(autoFinish); ui.removeCallbacks(endAskTimeout)
        cancelPendingGuide(); cancelPendingStart()
        hideGuideViews(); guideOpen = false
        (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        banner?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null; banner = null; actions = null; endAsk = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) finish()
        releaseFocus()
        tts?.shutdown(); tts = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
