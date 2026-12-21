package kr.commutenavi

import android.net.Uri
import org.json.JSONObject

data class Stop(val name: String, val time: String, val lat: Double, val lng: Double)

/** 노선 한 번 운행. 구간 = 시작 정류장 + 경유지 maxVia개 + 끝 정류장 (끝이 다음 구간의 시작) */
class Trip(json: String) {
    val routeId: String
    val name: String
    val departure: String
    val stops: List<Stop>
    val segments: List<IntRange>   // 정류장 인덱스 범위
    val maxVia: Int
    // 카카오맵 [안내 시작] 버튼 자리에 깜빡이는 빨간 네모 (관리 화면 "앱 설정"에서 정함, 화면 크기 대비 %)
    val hintOn: Boolean
    val hintX: Double; val hintY: Double; val hintW: Double; val hintH: Double
    // 일찍 출발 음성 안내 (관리 화면 "앱 설정"). 음량 0~100
    val voiceOn: Boolean
    val voiceVol: Int

    init {
        val o = JSONObject(json)
        routeId = o.optString("id")
        name = o.optString("name")
        departure = o.optString("departure")
        val arr = o.getJSONArray("stops")
        stops = (0 until arr.length()).map {
            val s = arr.getJSONObject(it)
            Stop(s.optString("name"), s.optString("time"), s.optDouble("lat", Double.NaN), s.optDouble("lng", Double.NaN))
        }
        maxVia = o.optInt("maxVia", 5)
        val h = o.optJSONObject("hint")
        hintOn = h?.optBoolean("on", true) ?: true
        // 예전 기본값(75, 93, 46, 8)은 버튼 오른쪽 아래로 치우쳐서, 저장돼 있어도 새 기본값으로 바꿔 씀
        val old = h != null && h.optDouble("x") == 75.0 && h.optDouble("y") == 93.0 && h.optDouble("w") == 46.0 && h.optDouble("h") == 8.0
        val hh = if (old) null else h
        hintX = hh?.optDouble("x", HINT_X) ?: HINT_X
        hintY = hh?.optDouble("y", HINT_Y) ?: HINT_Y
        hintW = hh?.optDouble("w", HINT_W) ?: HINT_W
        hintH = hh?.optDouble("h", HINT_H) ?: HINT_H
        val v = o.optJSONObject("voice")
        voiceOn = v?.optBoolean("on", true) ?: true
        voiceVol = (v?.optInt("vol", VOICE_VOL) ?: VOICE_VOL).coerceIn(0, 100)
        val segs = mutableListOf<IntRange>()
        var i = 0
        while (i < stops.size - 1) {
            val e = minOf(i + maxVia + 1, stops.size - 1)
            segs.add(i..e); i = e
        }
        segments = segs
    }

    /** 카카오맵 앱 자동차 길찾기 주소 */
    fun kakaoMapUri(seg: Int): Uri {
        val r = segments[seg]
        val ll = { s: Stop -> "${s.lat},${s.lng}" }
        val sb = StringBuilder("kakaomap://route?sp=").append(ll(stops[r.first]))
        val vias = (r.first + 1 until r.last).map { stops[it] }
        vias.forEachIndexed { k, v -> sb.append("&vp").append(if (k == 0) "" else "${k + 1}").append("=").append(ll(v)) }
        if (vias.isNotEmpty()) sb.append("&vn=").append(Uri.encode(vias[0].name))
        sb.append("&ep=").append(ll(stops[r.last])).append("&by=CAR")
        return Uri.parse(sb.toString())
    }

    /** 출발 위치(위도,경도)에서 from..to 정류장 (to가 목적지, 사이가 경유지) */
    fun kakaoMapUri(spLat: Double, spLng: Double, from: Int, to: Int): Uri {
        val ll = { s: Stop -> "${s.lat},${s.lng}" }
        val sb = StringBuilder("kakaomap://route?sp=").append("$spLat,$spLng")
        val vias = (from until to).map { stops[it] }
        vias.forEachIndexed { k, v -> sb.append("&vp").append(if (k == 0) "" else "${k + 1}").append("=").append(ll(v)) }
        if (vias.isNotEmpty()) sb.append("&vn=").append(Uri.encode(vias[0].name))
        sb.append("&ep=").append(ll(stops[to])).append("&by=CAR")
        return Uri.parse(sb.toString())
    }

    fun segOf(stopIdx: Int): Int = segments.indexOfFirst { stopIdx > it.first && stopIdx <= it.last }.coerceAtLeast(0)
}

// 카카오맵 길찾기 화면 아래 파란 [안내 시작] 버튼 자리 (화면 전체 대비 %, 2026-12-21 기사 폰 영상에서 잼)
const val HINT_X = 50.0
const val HINT_Y = 90.0
const val HINT_W = 88.0
const val HINT_H = 6.0
const val VOICE_VOL = 70

fun distM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val r = Math.PI / 180
    val dLat = (lat2 - lat1) * r
    val dLng = (lng2 - lng1) * r
    val x = Math.sin(dLat / 2).let { it * it } +
        Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.sin(dLng / 2).let { it * it }
    return 2 * 6371000 * Math.asin(Math.sqrt(x))
}
