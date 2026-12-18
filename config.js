// 공통 설정
window.APP = {
  KAKAO_JS_KEY: "2f7e74dd2c6db2a52c74ba25e2c28050",
  NAV_APP: "kakaomap",        // "kakaomap": 카카오맵 앱(경유지 5개) / "kakaonavi": 카카오내비 앱(웹 연동은 경유지 3개)
  MAX_VIA: 5,                 // 구간당 경유지 수: kakaomap 5, kakaonavi 3
  ARRIVE_RADIUS_M: 300,       // 구간 끝 정류장에서 이 거리 안이면 도착으로 봄
  REPO: "sptour/commute-navi"
};
// 좌표 없는 정류장을 이름으로 찾기 (카카오 장소검색). 찾은 결과는 폰/PC에 저장해 다시 검색하지 않음
window.geocodeStops = function (stops, onDone) {
  const ps = new kakao.maps.services.Places();
  let pending = 0;
  stops.forEach((st, i) => {
    if (st.lat) return;
    const ck = "geo:" + st.name, c = localStorage.getItem(ck);
    if (c) { Object.assign(st, JSON.parse(c)); return; }
    pending++;
    const q = st.name.replace(/버스정류장|택시정류장|직행버스정류장|정류장/g, "").trim();
    ps.keywordSearch(q, (data, status) => {
      if (status === kakao.maps.services.Status.OK) {
        const g = { lat: +data[0].y, lng: +data[0].x };
        Object.assign(st, g); delete st.notFound; localStorage.setItem(ck, JSON.stringify(g));
      } else st.notFound = true;
      if (--pending === 0) onDone();
    });
  });
  if (pending === 0) onDone();
};
window.distM = function (a, b) {
  const R = 6371000, r = Math.PI / 180;
  const dLat = (b.lat - a.lat) * r, dLng = (b.lng - a.lng) * r;
  const x = Math.sin(dLat / 2) ** 2 + Math.cos(a.lat * r) * Math.cos(b.lat * r) * Math.sin(dLng / 2) ** 2;
  return 2 * R * Math.asin(Math.sqrt(x));
};
window.loadKakao = function (cb, onErr) {
  let n = 0; const done = () => { if (++n === 2) cb(); };
  const s = document.createElement("script");
  s.src = "https://t1.kakaocdn.net/kakao_js_sdk/2.7.4/kakao.min.js";
  s.onload = () => { Kakao.init(APP.KAKAO_JS_KEY); done(); };
  s.onerror = () => onErr("카카오 SDK를 불러오지 못했습니다.");
  document.head.appendChild(s);
  const m = document.createElement("script");
  m.src = "https://dapi.kakao.com/v2/maps/sdk.js?appkey=" + APP.KAKAO_JS_KEY + "&libraries=services&autoload=false";
  m.onload = () => kakao.maps.load(done);
  m.onerror = () => onErr("카카오 지도 SDK를 불러오지 못했습니다. 도메인 등록과 카카오맵 활성화를 확인하세요.");
  document.head.appendChild(m);
};

// 운행 요일: 0=일 1=월 … 6=토. 비어 있으면 매일
window.DAY_NAMES = ["일", "월", "화", "수", "목", "금", "토"];
window.daysLabel = function (days) {
  if (!days || !days.length || days.length === 7) return "";
  const k = [...days].sort((a, b) => a - b).join("");
  if (k === "12345") return "평일";
  if (k === "06") return "주말";
  if (k === "123456") return "월~토";
  return [...days].sort((a, b) => ((a + 6) % 7) - ((b + 6) % 7)).map(d => DAY_NAMES[d]).join("·");
};
window.runsToday = r => !r.days || !r.days.length || r.days.includes(new Date().getDay());
