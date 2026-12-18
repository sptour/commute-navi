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
        const val CH = "trip"
        @Volatile var running = false
        @Volatile var routeId = ""
        @Volatile var seg = 0
    }

    private var trip: Trip? = null
    private var nextIdx = 1              // 다음에 도착할 정류장
    private var atIdx = -1               // 지금 정차 중인 정류장 (없으면 -1). 떠나면 다음 정류장으로 바뀜
    private lateinit var wm: WindowManager
    private var bubble: LinearLayout? = null
    private var line1: TextView? = null
    private var line2: TextView? = null
    private var banner: TextView? = null
    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH, "운행 안내", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { finish(); return START_NOT_STICKY }
        val json = intent?.getStringExtra("route") ?: return START_NOT_STICKY
        val t = try { Trip(json) } catch (e: Exception) {
            Toast.makeText(this, "노선 정보를 읽지 못했습니다.", Toast.LENGTH_LONG).show(); return START_NOT_STICKY
        }
        if (t.segments.isEmpty()) return START_NOT_STICKY
        trip = t
        seg = intent.getIntExtra("seg", 0).coerceIn(0, t.segments.size - 1)
        routeId = t.routeId
        nextIdx = t.segments[seg].first + 1
        atIdx = -1
        running = true

        val n = notification("운행 시작: ${t.name}")
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(1, n)
        startLocation()
        showBubble()
        update(null)
        openRoute(seg)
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
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 5f, this, Looper.getMainLooper())
        } catch (e: Exception) { }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this, Looper.getMainLooper())
        } catch (e: Exception) { }
    }

    override fun onLocationChanged(loc: Location) {
        val t = trip ?: return
        // 정차 중: 정류장에서 (도착 반경 + 30m) 넘게 벗어나면 출발로 보고 다음 정류장으로
        if (atIdx >= 0) {
            val s = t.stops[atIdx]
            if (distM(loc.latitude, loc.longitude, s.lat, s.lng) > ARRIVE_M + 30) { nextIdx = atIdx + 1; atIdx = -1 }
            update(loc); return
        }
        val r = t.segments[seg]
        // 현재 구간에서 도착 반경 안에 들어온 가장 뒤 정류장 (정류장 하나를 놓쳐도 따라감)
        var reached = -1
        for (i in nextIdx..r.last) {
            val s = t.stops[i]
            if (!s.lat.isNaN() && distM(loc.latitude, loc.longitude, s.lat, s.lng) <= ARRIVE_M) reached = i
        }
        if (reached >= 0) {
            atIdx = reached
            if (reached == t.stops.size - 1) {
                showBanner("🏁 종점 도착: ${t.stops[reached].name}\n운행을 종료합니다")
                ui.postDelayed({ finish() }, 8000)
                return
            }
            if (reached == r.last) {
                seg += 1
                showBanner("${seg}구간 도착 → ${seg + 1}구간 안내 시작\n카카오맵에서 [안내 시작]을 눌러 주세요")
                ui.postDelayed({ openRoute(seg) }, 2500)
            }
        }
        update(loc)
    }

    private fun openRoute(s: Int) {
        val t = trip ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, t.kakaoMapUri(s)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
        line2?.text = "${if (s.time.isNotBlank()) "출발 ${s.time}" else ""}$d  (${seg + 1}/${t.segments.size}구간)"
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(1, notification("${if (stopped) "정차 중" else "다음"} ${s.name} ${s.time}"))
    }

    // ===== 내비 위 작은 창 =====
    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null || !Settings.canDrawOverlays(this)) return
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xF2C31F3A.toInt()); cornerRadius = 14 * dp; setStroke((2 * dp).toInt(), 0xFFFACC15.toInt()) }
        }
        line1 = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; maxLines = 1 }
        line2 = TextView(this).apply { setTextColor(0xFFFDE68A.toInt()); textSize = 15f; typeface = Typeface.DEFAULT_BOLD }
        box.addView(line1); box.addView(line2)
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

    private fun showBanner(text: String) {
        ui.post {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            if (!Settings.canDrawOverlays(this)) return@post
            banner?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            val dp = resources.displayMetrics.density
            val tv = TextView(this).apply {
                this.text = text; setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding((20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt())
                background = GradientDrawable().apply { setColor(0xFFC31F3A.toInt()); cornerRadius = 18 * dp; setStroke((4 * dp).toInt(), 0xFFFACC15.toInt()) }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER; horizontalMargin = 0.05f }
            wm.addView(tv, lp); banner = tv
            ui.postDelayed({ try { wm.removeView(tv) } catch (_: Exception) {}; if (banner === tv) banner = null }, 6000)
        }
    }

    private fun finish() {
        running = false
        (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        banner?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null; banner = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) finish()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
