// Firebase 로그인·데이터 (기사 화면과 관리 화면 공통)
import { initializeApp, deleteApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import { getAuth, signInWithEmailAndPassword, signOut, onAuthStateChanged, createUserWithEmailAndPassword,
         browserLocalPersistence, setPersistence } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import { getFirestore, doc, getDoc, getDocs, setDoc, deleteDoc, collection, writeBatch, serverTimestamp, onSnapshot, Timestamp, query, where }
  from "https://www.gstatic.com/firebasejs/10.12.2/firebase-firestore.js";

export const firebaseConfig = {
  apiKey: "AIzaSyATp1-CQkNnDJWj-H0ke020xviBYxMBMj0",
  authDomain: "sptourbus.firebaseapp.com",
  projectId: "sptourbus",
  storageBucket: "sptourbus.firebasestorage.app",
  messagingSenderId: "721271767469",
  appId: "1:721271767469:web:6dc98a41d893484c22a124"
};
const app = initializeApp(firebaseConfig);
export const auth = getAuth(app);
export const db = getFirestore(app);
setPersistence(auth, browserLocalPersistence); // 한 번 로그인하면 폰에 유지

// 기사는 짧은 아이디 + 숫자 비번만 입력. 안에서 이메일/비밀번호 형식으로 바꿈
const DOMAIN = "@sptourbus.firebaseapp.com";
export const normId = id => String(id).trim().toLowerCase();
const pw = pin => String(pin).trim() + "#sp"; // Firebase 비밀번호 6자 이상 조건 맞추기 (숫자 4자리도 가능)
export const validPin = pin => /^\d{4,8}$/.test(String(pin).trim());

/** 로그인. 성공하면 {uid, profile}. 실패하면 한국어 메시지로 throw */
export async function login(loginId, pin) {
  const id = normId(loginId);
  if (!id) throw new Error("아이디를 넣어 주세요.");
  const lg = await getDoc(doc(db, "logins", id));
  if (!lg.exists()) throw new Error("없는 아이디입니다.");
  try { await signInWithEmailAndPassword(auth, lg.data().email, pw(pin)); }
  catch (e) { throw new Error(/too-many/.test(e.code) ? "여러 번 틀려서 잠시 막혔습니다. 몇 분 뒤 다시 해 주세요." : "비밀번호가 맞지 않습니다."); }
  const p = await myProfile();
  await claimSession(true).catch(() => {}); // 규칙 붙여넣기 전에도 로그인은 되게
  return p;
}
export const logout = () => { stopWatch(); return signOut(auth); };

// ===== 아이디 하나에 기기 하나 =====
// 로그인한 시각(auth_time)을 sessions/{uid}에 적어 둠. 다른 기기에서 로그인하면 값이 바뀌고,
// 예전 기기는 값이 달라진 걸 보고 바로 로그아웃. 노선 읽기도 보안 규칙에서 같은 값일 때만 허용.
function deviceName() {
  const ua = navigator.userAgent;
  if (window.NaviApp) return "안드로이드 앱";
  if (/iPhone|iPad|iPod/.test(ua)) return "아이폰";
  if (/Android/.test(ua)) return "안드로이드 웹";
  return "PC";
}
async function myAuthTime() {
  const r = await auth.currentUser.getIdTokenResult();
  return Number(r.claims.auth_time);
}
/** 이 기기를 사용 기기로 등록. force=false면 기록이 없을 때만 (예전에 로그인해 둔 폰) */
export async function claimSession(force) {
  const u = auth.currentUser; if (!u) return;
  const ref = doc(db, "sessions", u.uid);
  if (!force && (await getDoc(ref)).exists()) return;
  await setDoc(ref, { authTime: await myAuthTime(), device: deviceName(), at: serverTimestamp() });
}
let unwatch = null;
function stopWatch() { if (unwatch) { unwatch(); unwatch = null; } }
/** 다른 기기에서 같은 아이디로 로그인하면 onKicked 호출 (관리자는 제외) */
export async function watchSession(profile, onKicked) {
  stopWatch();
  const u = auth.currentUser; if (!u || profile.role === "admin") return;
  await claimSession(false);
  const mine = await myAuthTime();
  unwatch = onSnapshot(doc(db, "sessions", u.uid), async s => {
    if (s.exists() && s.data().authTime > mine) {
      stopWatch(); await signOut(auth);
      onKicked("다른 폰에서 같은 아이디로 로그인해서 이 폰은 로그아웃되었습니다.");
    }
  }, () => {});
}
export async function listSessions() {
  const snap = await getDocs(collection(db, "sessions"));
  const m = {}; snap.docs.forEach(d => m[d.id] = d.data()); return m;
}

/** 내 직원 정보. 차단됐거나 없으면 로그아웃하고 throw */
export async function myProfile() {
  const u = auth.currentUser; if (!u) return null;
  const p = await getDoc(doc(db, "users", u.uid));
  if (!p.exists() || p.data().active !== true) {
    await signOut(auth);
    throw new Error("사용이 중지된 계정입니다. 사무실에 문의해 주세요.");
  }
  return { uid: u.uid, ...p.data() };
}
/** 로그인 상태가 정해지면 한 번 알려 줌 (새로고침 후 자동 로그인 포함) */
export function whenAuthReady() {
  return new Promise(res => { const off = onAuthStateChanged(auth, u => { off(); res(u); }); });
}

// ===== 노선 =====
export async function loadRoutes() {
  const snap = await getDocs(collection(db, "routes"));
  return snap.docs.map(d => ({ id: d.id, ...d.data() }));
}
export async function saveRoutes(routes, removedIds) {
  const b = writeBatch(db);
  routes.forEach(r => { const { id, ...rest } = r; b.set(doc(db, "routes", id), { ...rest, updatedAt: serverTimestamp() }); });
  (removedIds || []).forEach(id => b.delete(doc(db, "routes", id)));
  await b.commit();
}

// ===== 대차 기사용 임시 링크 =====
// shares/{토큰}에 그 순간의 노선을 복사해 둠. 링크를 아는 사람은 로그인 없이 기한까지만 볼 수 있음 (보안 규칙에서 막음)
function newToken() {
  const b = crypto.getRandomValues(new Uint8Array(16));
  return btoa(String.fromCharCode(...b)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
/** 관리자: 노선 하나의 임시 링크 토큰 만들기. until은 Date (이 시각까지 열림) */
export async function createShare(route, until) {
  const token = newToken();
  await setDoc(doc(db, "shares", token), {
    routeId: route.id, name: route.name, departure: route.departure, notice: route.notice || "",
    stops: route.stops.map(s => { const o = { name: s.name, time: s.time || "" }; if (s.lat) { o.lat = +s.lat; o.lng = +s.lng; } return o; }),
    expiresAt: Timestamp.fromDate(until), createdAt: serverTimestamp(), by: auth.currentUser ? auth.currentUser.uid : ""
  });
  return token;
}
/** 관리자: 이 노선의 임시 링크 목록 (기한 지난 것 포함) */
export async function listShares(routeId) {
  const snap = await getDocs(query(collection(db, "shares"), where("routeId", "==", routeId)));
  return snap.docs.map(d => ({ token: d.id, ...d.data(), until: d.data().expiresAt.toDate() }))
    .sort((a, b) => b.until - a.until);
}
export const deleteShare = token => deleteDoc(doc(db, "shares", token));
/** 누구나: 링크로 노선 열기. 기한이 지났거나 끊긴 링크면 null */
export async function loadShare(token) {
  try {
    const s = await getDoc(doc(db, "shares", token));
    if (!s.exists()) return null;
    const d = s.data(), until = d.expiresAt.toDate();
    if (until < new Date()) return null;
    return { id: "share-" + token.slice(0, 8), name: d.name, departure: d.departure, notice: d.notice, stops: d.stops, until };
  } catch (e) { return null; } // 기한 지나면 보안 규칙이 막음
}

// ===== 직원 (관리자 전용) =====
export async function listUsers() {
  const snap = await getDocs(collection(db, "users"));
  return snap.docs.map(d => ({ uid: d.id, ...d.data() })).filter(u => !u.replacedBy);
}
// 다른 계정을 만들 때 관리자 로그인이 풀리지 않도록 보조 앱으로 생성
async function createAuthAccount(email, pin) {
  const tmp = initializeApp(firebaseConfig, "tmp" + Date.now());
  try { const c = await createUserWithEmailAndPassword(getAuth(tmp), email, pw(pin)); return c.user.uid; }
  finally { await deleteApp(tmp); }
}
export async function addUser({ loginId, name, pin, role, vehicle }) {
  const id = normId(loginId);
  if (!/^[a-z0-9가-힣._-]{2,20}$/.test(id)) throw new Error("아이디는 2~20자 한글·영문·숫자로 해 주세요.");
  if (!validPin(pin)) throw new Error("비밀번호는 숫자 4~8자리로 해 주세요.");
  if ((await getDoc(doc(db, "logins", id))).exists()) throw new Error("이미 있는 아이디입니다.");
  const email = encodeURIComponent(id).replace(/%/g, "") + "." + Date.now().toString(36) + DOMAIN;
  const uid = await createAuthAccount(email, pin);
  const b = writeBatch(db);
  b.set(doc(db, "users", uid), { loginId: id, name: name || id, role: role || "driver", vehicle: (vehicle || "").trim(), active: true, createdAt: serverTimestamp() });
  b.set(doc(db, "logins", id), { email, uid });
  await b.commit();
}
export async function setActive(uid, active) {
  const p = (await getDoc(doc(db, "users", uid))).data();
  await setDoc(doc(db, "users", uid), { ...p, active });
}
/** 기사 차종 (비우면 모든 노선 보임) */
export async function setVehicle(uid, vehicle) {
  const p = (await getDoc(doc(db, "users", uid))).data();
  await setDoc(doc(db, "users", uid), { ...p, vehicle: (vehicle || "").trim() });
}
/** 비번 재설정: 새 계정을 만들고 아이디를 새 계정에 연결, 옛 계정은 막음 */
export async function resetPin(uid, pin) {
  if (!validPin(pin)) throw new Error("비밀번호는 숫자 4~8자리로 해 주세요.");
  const p = (await getDoc(doc(db, "users", uid))).data();
  const email = encodeURIComponent(p.loginId).replace(/%/g, "") + "." + Date.now().toString(36) + DOMAIN;
  const nuid = await createAuthAccount(email, pin);
  const b = writeBatch(db);
  b.set(doc(db, "users", nuid), { loginId: p.loginId, name: p.name, role: p.role, vehicle: p.vehicle || "", active: p.active, createdAt: serverTimestamp() });
  b.set(doc(db, "users", uid), { ...p, active: false, replacedBy: nuid });
  b.set(doc(db, "logins", p.loginId), { email, uid: nuid });
  await b.commit();
}
export async function removeUser(uid) {
  const p = (await getDoc(doc(db, "users", uid))).data();
  const b = writeBatch(db);
  b.set(doc(db, "users", uid), { ...p, active: false, replacedBy: "deleted" });
  b.delete(doc(db, "logins", p.loginId));
  await b.commit();
}

// ===== 최초 관리자 만들기 (한 번만 가능) =====
// 앱 설정 (meta/app): 카카오맵 [안내 시작] 버튼 자리 깜빡이는 네모 등. 못 읽으면 기본값
export async function loadAppSettings() {
  try { return (await getDoc(doc(db, "meta", "app"))).data() || {}; } catch (e) { return {}; }
}
export async function saveAppSettings(o) { await setDoc(doc(db, "meta", "app"), o, { merge: true }); }
export async function isSetupDone() { return (await getDoc(doc(db, "meta", "setup"))).exists(); }
export async function setupFirstAdmin({ loginId, name, pin }) {
  const id = normId(loginId);
  if (!validPin(pin)) throw new Error("비밀번호는 숫자 4~8자리로 해 주세요.");
  const email = encodeURIComponent(id).replace(/%/g, "") + "." + Date.now().toString(36) + DOMAIN;
  const c = await createUserWithEmailAndPassword(auth, email, pw(pin));
  const uid = c.user.uid;
  const b = writeBatch(db);
  b.set(doc(db, "meta", "setup"), { adminUid: uid, at: serverTimestamp() });
  b.set(doc(db, "users", uid), { loginId: id, name: name || id, role: "admin", active: true, createdAt: serverTimestamp() });
  b.set(doc(db, "logins", id), { email, uid });
  await b.commit();
}
