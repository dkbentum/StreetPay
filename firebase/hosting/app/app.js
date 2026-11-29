// TransPay web app: a browser linked to a TransPay Server phone through Firebase.
// - Linking: the server phone's QR link carries a link key K (in the #fragment, never sent to any server).
//   This browser proves it holds K; the server phone approves with the admin PIN and gives this
//   device the data key D, wrapped with K.
// - K is kept on this device only, locked with the app PIN (PBKDF2 + AES-GCM).
// - Transactions arrive encrypted with D; Firebase only sees ciphertext, the time and the seen flag.
// Every value from the data is shown with textContent, never as HTML.

import { initializeApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import { getAuth, signInAnonymously } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import {
  getFirestore, doc, collection, query, orderBy, limit, onSnapshot, setDoc, getDoc, updateDoc, deleteDoc, serverTimestamp
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-firestore.js";

const $ = (id) => document.getElementById(id);
const SCREENS = ["screen-link", "screen-wait", "screen-none", "screen-lock", "screen-removed", "screen-main"];
const show = (id) => SCREENS.forEach((s) => $(s).classList.toggle("hidden", s !== id));
const STORE = "transpay.web.v1";
const PBKDF2_ITERATIONS = 310000;
const AUTO_LOCK_MS = 10 * 60 * 1000;

const app = initializeApp(window.TRANSPAY_FIREBASE_CONFIG);
const auth = getAuth(app);
const db = getFirestore(app);

// ---------------- small helpers ----------------
const enc = new TextEncoder();
const dec = new TextDecoder();
const b64 = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes)));
const unb64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
const unb64url = (s) => unb64(s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4));
const load = () => { try { return JSON.parse(localStorage.getItem(STORE)) || null; } catch { return null; } };
const save = (v) => (v ? localStorage.setItem(STORE, JSON.stringify(v)) : localStorage.removeItem(STORE));

async function aesKey(raw) { return crypto.subtle.importKey("raw", raw, "AES-GCM", false, ["encrypt", "decrypt"]); }

async function sealBytes(key, bytes, aad) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: aad ? enc.encode(aad) : undefined }, key, bytes);
  const out = new Uint8Array(12 + ct.byteLength); out.set(iv); out.set(new Uint8Array(ct), 12);
  return b64(out);
}

/** Same format as the phone: base64(iv || ciphertext+tag). Throws if changed or wrong key. */
async function openBytes(key, sealed, aad) {
  const all = unb64(sealed);
  const params = { name: "AES-GCM", iv: all.slice(0, 12) };
  if (aad) params.additionalData = enc.encode(aad);
  return new Uint8Array(await crypto.subtle.decrypt(params, key, all.slice(12)));
}

async function linkProof(k, sid, uid) {
  const key = await crypto.subtle.importKey("raw", k, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return b64(await crypto.subtle.sign("HMAC", key, enc.encode(`link|${sid}|${uid}`)));
}

async function pinKey(pin, salt) {
  const base = await crypto.subtle.importKey("raw", enc.encode(pin), "PBKDF2", false, ["deriveKey"]);
  return crypto.subtle.deriveKey({ name: "PBKDF2", salt, iterations: PBKDF2_ITERATIONS, hash: "SHA-256" },
    base, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
}

async function currentUid() {
  await auth.authStateReady();
  if (!auth.currentUser) await signInAnonymously(auth);
  return auth.currentUser.uid;
}

function guessName() {
  const ua = navigator.userAgent;
  if (/iPhone/.test(ua)) return "iPhone";
  if (/iPad/.test(ua)) return "iPad";
  if (/Android/.test(ua)) return "Android browser";
  if (/Macintosh/.test(ua)) return "Mac";
  if (/Windows/.test(ua)) return "Windows laptop";
  return "Web device";
}

// ---------------- state ----------------
let linkKey = null;      // Uint8Array K, in memory only while unlocked
let dataKey = null;      // CryptoKey D
let dataVersion = 0;
let unsubs = [];
let txs = [];            // decrypted, newest first
let filter = "all";
let firstFeed = true;
let hiddenAt = 0;
const stop = () => { unsubs.forEach((u) => u()); unsubs = []; };

// ---------------- start ----------------
async function start() {
  if (!window.TRANSPAY_FIREBASE_CONFIG) { show("screen-none"); return; }
  const m = location.hash.match(/^#link=([0-9a-f]+)\.([A-Za-z0-9_-]+)$/);
  if (m) {
    history.replaceState(null, "", location.pathname); // the key must not stay in the address bar
    const k = unb64url(m[2]);
    if (k.length === 32) { showLink(m[1], k); return; }
  }
  const s = load();
  if (!s) { show("screen-none"); return; }
  if (s.status === "pending") { showWait(); return; }
  showLock();
}

// ---------------- linking ----------------
function showLink(sid, k) {
  $("link-name").value = guessName();
  $("link-error").textContent = "";
  show("screen-link");
  $("link-form").onsubmit = async (e) => {
    e.preventDefault();
    const name = $("link-name").value.trim().slice(0, 40);
    const pin = $("link-pin").value, pin2 = $("link-pin2").value;
    if (!/^\d{4,6}$/.test(pin)) { $("link-error").textContent = "The app PIN must be 4 to 6 digits."; return; }
    if (pin !== pin2) { $("link-error").textContent = "The two PINs don't match."; return; }
    if (!name) { $("link-error").textContent = "Give this device a name."; return; }
    $("link-submit").disabled = true;
    try {
      const uid = await currentUid();
      await setDoc(doc(db, "links", sid, "requests", uid), { name, proof: await linkProof(k, sid, uid), createdAt: serverTimestamp() });
      const salt = crypto.getRandomValues(new Uint8Array(16));
      const wK = await sealBytes(await pinKey(pin, salt), k, "linkkey");
      save({ sid, uid, name, salt: b64(salt), wK, status: "pending", fails: 0, lockUntil: 0 });
      linkKey = k;
      showWait();
    } catch (err) {
      console.warn(err);
      $("link-error").textContent = "Couldn't reach the server phone's link. Scan a fresh QR code and try again.";
    } finally {
      $("link-submit").disabled = false;
    }
  };
}

function showWait() {
  const s = load();
  show("screen-wait");
  stop();
  unsubs.push(onSnapshot(doc(db, "links", s.sid, "devices", s.uid), (snap) => {
    if (snap.exists() && snap.data().status === "approved") {
      save({ ...load(), status: "linked" });
      stop();
      if (linkKey) openMain(); else showLock();
    }
  }, () => {}));
  $("wait-cancel").onclick = async () => {
    stop();
    try { await deleteDoc(doc(db, "links", s.sid, "requests", s.uid)); } catch {}
    save(null); linkKey = null;
    show("screen-none");
  };
}

// ---------------- lock ----------------
function showLock(message) {
  stop(); linkKey = null; dataKey = null; txs = [];
  const s = load();
  $("lock-title").textContent = s?.name ? `TransPay · ${s.name}` : "TransPay";
  $("lock-error").textContent = message || "";
  $("lock-pin").value = "";
  show("screen-lock");
  $("lock-form").onsubmit = async (e) => {
    e.preventDefault();
    const st = load();
    const now = Date.now();
    if (st.lockUntil > now) { $("lock-error").textContent = `Too many tries. Wait ${Math.ceil((st.lockUntil - now) / 1000)} s.`; return; }
    try {
      linkKey = await openBytes(await pinKey($("lock-pin").value, unb64(st.salt)), st.wK, "linkkey");
      save({ ...st, fails: 0, lockUntil: 0 });
      openMain();
    } catch {
      const fails = (st.fails || 0) + 1;
      const wait = fails >= 5 ? Math.min(30000 * 2 ** (fails - 5), 30 * 60000) : 0;
      save({ ...st, fails, lockUntil: wait ? now + wait : 0 });
      $("lock-error").textContent = wait ? `Wrong PIN. Wait ${Math.round(wait / 1000)} s before trying again.` : "Wrong PIN.";
      $("lock-pin").value = "";
    }
  };
}

document.addEventListener("visibilitychange", () => {
  if (document.hidden) hiddenAt = Date.now();
  else if (linkKey && hiddenAt && Date.now() - hiddenAt > AUTO_LOCK_MS) showLock("Locked after 10 minutes away.");
});

// ---------------- main ----------------
function openMain() {
  const s = load();
  show("screen-main");
  firstFeed = true;
  stop();
  // Device record: our wrapped data key, or gone if this device was removed.
  unsubs.push(onSnapshot(doc(db, "links", s.sid, "devices", s.uid), async (snap) => {
    if (!snap.exists()) { stop(); save(null); linkKey = null; show("screen-removed"); return; }
    const d = snap.data();
    if (d.keyVersion === dataVersion && dataKey) return;
    try {
      const raw = await openBytes(await aesKey(linkKey), d.wrappedKey, `datakey|${d.keyVersion}`);
      dataKey = await aesKey(raw);
      dataVersion = d.keyVersion;
      listenFeed(s);
    } catch (err) {
      console.warn(err);
      setConn("Key error", "bad");
    }
  }, (err) => { console.warn(err); setConn("No access", "bad"); }));
}

let feedUnsub = null;
function listenFeed(s) {
  feedUnsub?.();
  const q = query(collection(db, "links", s.sid, "tx"), orderBy("at", "desc"), limit(200));
  feedUnsub = onSnapshot(q, { includeMetadataChanges: true }, async (snap) => {
    setConn(snap.metadata.fromCache ? "Offline" : "Live", snap.metadata.fromCache ? "bad" : "ok");
    const fresh = [];
    for (const d of snap.docs) {
      const v = d.data();
      if (v.v !== dataVersion) continue;
      try {
        const tx = JSON.parse(dec.decode(await openBytes(dataKey, v.c, `tx|v${v.v}`)));
        fresh.push({ ...tx, id: d.id, seen: !!v.seen });
      } catch { /* not for this key */ }
    }
    if (!firstFeed && $("opt-voice").checked) {
      const known = new Set(txs.map((t) => t.id));
      fresh.filter((t) => !known.has(t.id) && !t.seen).forEach(speak);
    }
    firstFeed = false;
    txs = fresh;
    render();
  }, (err) => { console.warn(err); setConn("No access", "bad"); });
  unsubs.push(() => { feedUnsub?.(); feedUnsub = null; });
}

function setConn(text, tone) { const el = $("conn"); el.textContent = text; el.className = "pill " + (tone || ""); }

const money = (n) => "GHS " + Number(n || 0).toFixed(2);
const isOut = (t) => t.transactionType === "CASH_OUT";
const isToday = (ms) => new Date(ms).toDateString() === new Date().toDateString();

function render() {
  const list = $("list");
  const rows = txs.filter((t) =>
    filter === "all" || (filter === "unseen" && !t.seen) || (filter === "in" && !isOut(t)) || (filter === "out" && isOut(t)));
  const ok = txs.filter((t) => !t.suspicious && isToday(t.timestamp));
  $("stat-in").textContent = money(ok.filter((t) => !isOut(t)).reduce((a, t) => a + t.amount, 0));
  $("stat-out").textContent = "GHS -" + Number(ok.filter(isOut).reduce((a, t) => a + t.amount, 0)).toFixed(2);
  $("stat-unseen").textContent = String(txs.filter((t) => !t.seen).length);
  $("empty").classList.toggle("hidden", rows.length > 0);
  list.replaceChildren(...rows.map(card));
}

function el(tag, cls, text) { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }

function card(t) {
  const c = el("div", "card" + (isOut(t) ? " out" : "") + (t.seen ? " seen" : "") + (t.suspicious ? " sus" : ""));
  const head = el("div");
  head.append(el("span", "net " + String(t.network || "").toLowerCase()));
  if (t.suspicious) head.append(el("span", "badge-sus", "⚠ Suspicious"));
  c.append(head, el("div", "name", t.name || "Unknown"));
  if (t.suspicious) c.append(el("div", "reason", t.suspiciousReason || "Not from an official MoMo sender"));
  c.append(el("div", "amount", (isOut(t) ? "GHS -" : "GHS ") + Number(t.amount).toFixed(2)));
  const foot = el("div", "foot");
  foot.append(el("span", null, "ID: " + t.transactionId), el("span", "ref", t.reference || ""),
    el("span", null, new Date(t.timestamp).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })));
  c.append(foot);
  const actions = el("div", "card-actions");
  const b = el("button", null, t.seen ? "Mark unseen" : "Mark seen");
  b.onclick = () => setSeen(t, !t.seen, b);
  actions.append(b);
  c.append(actions);
  return c;
}

async function setSeen(t, seen, button) {
  const s = load();
  button.disabled = true;
  try {
    await updateDoc(doc(db, "links", s.sid, "tx", t.id), { seen, seenAt: Date.now(), seenBy: s.uid });
  } catch (err) {
    console.warn(err);
    button.disabled = false;
    alert("Couldn't update. Check the internet connection.");
  }
}

// ---------------- voice ----------------
function spokenAmount(n) {
  const p = Math.round(n * 100), c = Math.floor(p / 100), r = p % 100;
  const parts = [];
  if (c) parts.push(`${c} ${c === 1 ? "cedi" : "cedis"}`);
  if (r) parts.push(`${r} ${r === 1 ? "pesewa" : "pesewas"}`);
  return parts.join(" ") || "0 cedis";
}
function speak(t) {
  if (!("speechSynthesis" in window)) return;
  const net = t.network === "MTN" ? "M T N" : t.network === "AirtelTigo" ? "Airtel Tigo" : t.network;
  const who = (t.name || "an unknown sender").toLowerCase().replace(/\b\w/g, (x) => x.toUpperCase());
  const text = t.suspicious ? `Warning: suspicious message, not from MoMo. ${spokenAmount(t.amount)} from ${who}.`
    : isOut(t) ? `Sent ${spokenAmount(t.amount)} to ${who}, ${net}.` : `Received ${spokenAmount(t.amount)} from ${who}, ${net}.`;
  speechSynthesis.speak(new SpeechSynthesisUtterance(text));
}

// ---------------- menu ----------------
$("opt-voice").checked = localStorage.getItem("transpay.voice") === "1";
$("opt-voice").onchange = (e) => {
  localStorage.setItem("transpay.voice", e.target.checked ? "1" : "0");
  if (e.target.checked && "speechSynthesis" in window) speechSynthesis.speak(new SpeechSynthesisUtterance("Voice on."));
};
$("btn-menu").onclick = () => $("menu").classList.toggle("hidden");
$("btn-lock").onclick = () => { $("menu").classList.add("hidden"); showLock(); };
$("btn-unlink").onclick = async () => {
  if (!confirm("Unlink this device? You'll need the server phone's QR code to link it again.")) return;
  const s = load();
  stop();
  try { await deleteDoc(doc(db, "links", s.sid, "devices", s.uid)); } catch {}
  save(null); linkKey = null;
  $("menu").classList.add("hidden");
  show("screen-none");
};
$("removed-ok").onclick = () => show("screen-none");
document.querySelectorAll(".chip").forEach((b) => b.onclick = () => {
  filter = b.dataset.filter;
  document.querySelectorAll(".chip").forEach((x) => x.classList.toggle("active", x === b));
  render();
});

start().catch((err) => { console.error(err); show("screen-none"); });
