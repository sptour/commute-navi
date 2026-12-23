package kr.commutenavi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.*
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        // WebView 자체 여백은 화면에 반영이 안 돼서 바깥 틀에 여백을 줌 (카메라·상태바 아래부터 앱 시작)
        val root = android.widget.FrameLayout(this)
        root.addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        // Android 15+ 는 화면 끝까지 그리므로 상태바·내비바만큼 여백 (API 36 대상 필수)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        window.decorView.setBackgroundColor(0xFFC31F3A.toInt())  // 상태바 뒤는 상단과 같은 빨강
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setGeolocationEnabled(true)
        web.addJavascriptInterface(Bridge(), "NaviApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                if (u.scheme == "http" || u.scheme == "https") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) }
                catch (e: Exception) { Toast.makeText(this@MainActivity, "카카오맵 앱을 설치해 주세요.", Toast.LENGTH_LONG).show() }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) {
                cb.invoke(origin, true, false)
            }
        }
        web.loadUrl(BuildConfig.START_URL)
        askPermissions()
        askBatteryUnrestricted()
    }

    /** 삼성 등에서 절전 때문에 운행 중 작은 창·위치 추적이 꺼지지 않도록 "배터리 제한 없음" 안내 */
    private fun askBatteryUnrestricted() {
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("배터리 설정이 필요합니다")
            .setMessage("운행 중에 다음 정류장 안내가 꺼지지 않도록\n이 앱의 배터리 사용을 \"제한 없음\"으로 바꿔 주세요.\n\n다음 화면에서 [허용]을 누르면 됩니다.")
            .setPositiveButton("설정하기") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
            .setNegativeButton("나중에", null)
            .show()
    }

    private fun askPermissions() {
        val need = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        // 앱으로 돌아오면 화면에 현재 운행 상태를 알려 줌
        web.evaluateJavascript("window.onAppResume && window.onAppResume()", null)
    }

    inner class Bridge {
        @JavascriptInterface fun isApp(): Boolean = true

        @JavascriptInterface fun canOverlay(): Boolean = Settings.canDrawOverlays(this@MainActivity)

        @JavascriptInterface fun openOverlaySettings() {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }

        /** routeJson: {id,name,departure,maxVia,stops:[{name,time,lat,lng}]}, seg: 시작할 구간(0부터) */
        @JavascriptInterface fun startTrip(routeJson: String, seg: Int) {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread { askPermissions(); Toast.makeText(this@MainActivity, "위치 권한을 허용해 주세요.", Toast.LENGTH_LONG).show() }
                return
            }
            val i = Intent(this@MainActivity, TripService::class.java)
                .setAction(TripService.ACTION_START)
                .putExtra("route", routeJson).putExtra("seg", seg)
            ContextCompat.startForegroundService(this@MainActivity, i)
        }

        @JavascriptInterface fun stopTrip() {
            startService(Intent(this@MainActivity, TripService::class.java).setAction(TripService.ACTION_STOP))
        }

        /** {"running":true,"routeId":"..","seg":1,"endedRoute":"..","endedAt":0} (ended = 마지막으로 종료한 운행) */
        @JavascriptInterface fun status(): String = JSONObject()
            .put("running", TripService.running)
            .put("routeId", TripService.routeId)
            .put("seg", TripService.seg)
            .put("endedRoute", prefs().getString("endedRoute", ""))
            .put("endedAt", prefs().getLong("endedAt", 0L)).toString()

        private fun prefs() = getSharedPreferences(TripService.PREFS, MODE_PRIVATE)
    }
}
