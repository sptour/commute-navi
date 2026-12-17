// Firebase 로그인·데이터 (기사 화면과 관리 화면 공통)
import { initializeApp, deleteApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import { getAuth, signInWithEmailAndPassword, signOut, onAuthStateChanged, createUserWithEmailAndPassword,
         browserLocalPersistence, setPersistence } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import { getFirestore, doc, getDoc, getDocs, setDoc, deleteDoc, collection, writeBatch, serverTimestamp }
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
  return await myProfile();
}
export const logout = () => signOut(auth);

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
export async function addUser({ loginId, name, pin, role }) {
  const id = normId(loginId);
  if (!/^[a-z0-9가-힣._-]{2,20}$/.test(id)) throw new Error("아이디는 2~20자 한글·영문·숫자로 해 주세요.");
  if (!validPin(pin)) throw new Error("비밀번호는 숫자 4~8자리로 해 주세요.");
  if ((await getDoc(doc(db, "logins", id))).exists()) throw new Error("이미 있는 아이디입니다.");
  const email = encodeURIComponent(id).replace(/%/g, "") + "." + Date.now().toString(36) + DOMAIN;
  const uid = await createAuthAccount(email, pin);
  const b = writeBatch(db);
  b.set(doc(db, "users", uid), { loginId: id, name: name || id, role: role || "driver", active: true, createdAt: serverTimestamp() });
  b.set(doc(db, "logins", id), { email, uid });
  await b.commit();
}
export async function setActive(uid, active) {
  const p = (await getDoc(doc(db, "users", uid))).data();
  await setDoc(doc(db, "users", uid), { ...p, active });
}
/** 비번 재설정: 새 계정을 만들고 아이디를 새 계정에 연결, 옛 계정은 막음 */
export async function resetPin(uid, pin) {
  if (!validPin(pin)) throw new Error("비밀번호는 숫자 4~8자리로 해 주세요.");
  const p = (await getDoc(doc(db, "users", uid))).data();
  const email = encodeURIComponent(p.loginId).replace(/%/g, "") + "." + Date.now().toString(36) + DOMAIN;
  const nuid = await createAuthAccount(email, pin);
  const b = writeBatch(db);
  b.set(doc(db, "users", nuid), { loginId: p.loginId, name: p.name, role: p.role, active: p.active, createdAt: serverTimestamp() });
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
