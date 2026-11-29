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
const SCREENS = ["screen-ios-install", "screen-link", "screen-wait", "screen-none", "screen-lock", "screen-removed", "screen-main"];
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
  const m = location.hash.match(LINK_RE);
  if (m) {
    history.replaceState(null, "", location.pathname); // the key must not stay in the address bar
    const k = unb64url(m[2]);
    if (k.length === 32) {
      // iPhone Safari and Home Screen apps don't share storage: offer to install first and carry the link over.
      if (isIOS() && !isStandalone()) showIosInstall(m[1], k, m[0]); else showLink(m[1], k);
      return;
    }
  }
  const s = load();
  if (!s) { show("screen-none"); return; }
  if (s.status === "pending") { showWait(); return; }
  showLock();
}

// ---------------- installing as an app ----------------
const LINK_RE = /#link=([0-9a-f]+)\.([A-Za-z0-9_-]+)$/;
const isIOS = () => /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
const isStandalone = () => window.matchMedia("(display-mode: standalone)").matches || navigator.standalone === true;
let installPrompt = null; // Android/desktop Chrome: the browser's own install dialog

if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("sw.js", { scope: "/app/" }).catch((err) => console.warn("Service worker", err));
}

window.addEventListener("beforeinstallprompt", (e) => {
  e.preventDefault();
  installPrompt = e;
  refreshInstallButtons();
});
window.addEventListener("appinstalled", () => { installPrompt = null; refreshInstallButtons(); });

function refreshInstallButtons() {
  const canPrompt = !!installPrompt && !isStandalone();
  const iosGuide = isIOS() && !isStandalone();
  $("btn-install").classList.toggle("hidden", !(canPrompt || iosGuide));
  $("btn-install-none").classList.toggle("hidden", !(canPrompt || iosGuide));
  $("paste-box").classList.toggle("hidden", !(isIOS() && isStandalone()));
}

async function installApp() {
  if (installPrompt) {
    installPrompt.prompt();
    await installPrompt.userChoice.catch(() => null);
    installPrompt = null;
    refreshInstallButtons();
    return;
  }
  if (isIOS()) {
    const box = el("div");
    box.append(el("h2", null, "Add TransPay to your Home Screen"),
      el("p", null, "1. On the server phone, show a new QR code (Settings › Web devices › Link a web device) and scan it with this iPhone's camera."),
      el("p", null, "2. On the page that opens, tap Copy link, then Share ⬆︎ › Add to Home Screen."),
      el("p", null, "3. Open TransPay from your Home Screen and tap Paste link."),
      el("p", "small", "An iPhone keeps the Home Screen app separate from Safari, so the app is linked on its own. You can then unlink Safari."));
    openModal(box, row(btn("OK", null, closeModal)));
  }
}
$("btn-install").onclick = installApp;
$("btn-install-none").onclick = installApp;

function showIosInstall(sid, k, fragment) {
  const linkUrl = location.origin + "/app/" + fragment;
  $("ios-copied").textContent = "";
  show("screen-ios-install");
  $("ios-copy").onclick = async () => {
    try {
      await navigator.clipboard.writeText(linkUrl);
      $("ios-copied").textContent = "Link copied. Now tap Share ⬆︎ › Add to Home Screen.";
    } catch {
      $("ios-copied").textContent = "Couldn't copy. Use Safari instead below.";
    }
  };
  $("ios-safari").onclick = () => showLink(sid, k);
}

// Home Screen app on iPhone: take the link copied in Safari.
$("btn-paste").onclick = async () => {
  $("paste-error").textContent = "";
  try {
    const text = (await navigator.clipboard.readText()).trim();
    const m = text.match(LINK_RE);
    const k = m && unb64url(m[2]);
    if (!m || k.length !== 32) { $("paste-error").textContent = "That isn't a TransPay link. Copy it again from Safari."; return; }
    navigator.clipboard.writeText("").catch(() => {}); // don't leave the key on the clipboard
    showLink(m[1], k);
  } catch {
    $("paste-error").textContent = "Couldn't read the copied link. Tap Paste when iPhone asks.";
  }
};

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
  stop(); linkKey = null; dataKey = null; txs = []; closeModal();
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
  listenInbox(s);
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
    updateBalance();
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

// =====================================================================
// Stage 2: balance check and Send Cash, carried out by the Server phone
// Commands go to /links/{sid}/cmds encrypted with this device's link key K; replies come back
// to this device's inbox, also encrypted with K. Same messages as the paired Android phone uses.
// =====================================================================

const MTN_PREFIXES = ["024", "025", "053", "054", "055", "059"];
const BALANCE_TIMEOUT_MS = 120000;
const SEND_TIMEOUT_MS = 5 * 60000;
let current = null;          // { kind: "balance" | "send", requestId, timer, details }
let pinTimer = null;

const hex = (bytes) => Array.from(new Uint8Array(bytes), (b) => b.toString(16).padStart(2, "0")).join("");
const newId = () => hex(crypto.getRandomValues(new Uint8Array(16)));
const ghs = (p) => "GHS " + Math.floor(p / 100) + "." + String(p % 100).padStart(2, "0");

async function sendCmd(message) {
  const s = load();
  const ref = doc(collection(db, "links", s.sid, "cmds"));
  const k = await aesKey(linkKey);
  const c = await sealBytes(k, enc.encode(JSON.stringify({ v: 1, ...message })), "cmd|" + ref.id);
  await setDoc(ref, { by: s.uid, c, createdAt: serverTimestamp() });
}

function listenInbox(s) {
  const q = query(collection(db, "links", s.sid, "devices", s.uid, "inbox"), orderBy("createdAt"));
  unsubs.push(onSnapshot(q, async (snap) => {
    for (const ch of snap.docChanges()) {
      if (ch.type !== "added") continue;
      const d = ch.doc;
      deleteDoc(d.ref).catch(() => {});
      try {
        const k = await aesKey(linkKey);
        const msg = JSON.parse(dec.decode(await openBytes(k, d.data().c, "msg|" + d.id)));
        onMessage(msg);
      } catch (err) { console.warn("Unreadable reply", err); }
    }
  }, (err) => console.warn(err)));
}

function onMessage(m) {
  if (!current || m.requestId !== current.requestId) return; // only answers to what this device asked
  switch (m.t) {
    case "pinRequest": askPin(m); break;
    case "confirmRequest": askName(m); break;
    case "actionStatus": if (current.kind === "send" && !current.prompt) showProgress(m.step); break;
    case "balanceResult": finishBalance(m); break;
    case "actionResult": finishSend(m); break;
  }
}

// ---------------- modal ----------------
function openModal(...children) { $("modal-box").replaceChildren(...children); $("modal").classList.remove("hidden"); }
function closeModal() { $("modal").classList.add("hidden"); $("modal-box").replaceChildren(); clearInterval(pinTimer); }
function btn(text, cls, onclick) { const b = el("button", cls, text); b.type = "button"; b.onclick = onclick; return b; }
function row(...buttons) { const r = el("div", "row"); r.append(...buttons); return r; }
function input(label, attrs) {
  const l = el("label", null, label);
  const i = document.createElement("input");
  Object.entries(attrs || {}).forEach(([k, v]) => i.setAttribute(k, v));
  l.append(i);
  return [l, i];
}

// ---------------- balance ----------------
const when = (ms) => new Date(ms).toLocaleString([], { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });

function updateBalance() {
  const sms = txs.filter((t) => !t.suspicious && t.balance != null).sort((a, b) => b.timestamp - a.timestamp)[0];
  const ussd = JSON.parse(localStorage.getItem("transpay.ussdBalance") || "null");
  $("bal-sms").textContent = sms ? `From last SMS: GHS ${Number(sms.balance).toFixed(2)} · ${when(sms.timestamp)}` : "From last SMS: none yet";
  $("bal-ussd").textContent = ussd ? `Checked via USSD: ${ghs(ussd.current)} · ${when(ussd.at)}` : "Checked via USSD: not yet";
  const newest = [sms && { v: Math.round(sms.balance * 100), at: sms.timestamp }, ussd && { v: ussd.current, at: ussd.at }]
    .filter(Boolean).sort((a, b) => b.at - a.at)[0];
  $("bal-value").textContent = newest ? ghs(newest.v) : "—";
}

$("bal-refresh").onclick = async () => {
  if (current) return;
  $("bal-error").textContent = "";
  const requestId = newId();
  current = { kind: "balance", requestId,
    timer: setTimeout(() => finishBalance({ ok: false, reason: "No answer from the server phone." }), BALANCE_TIMEOUT_MS) };
  $("bal-refresh").classList.add("spin");
  try { await sendCmd({ t: "balanceRequest", requestId }); }
  catch (err) { console.warn(err); finishBalance({ ok: false, reason: "Couldn't reach the server phone. Check the internet." }); }
};

function finishBalance(m) {
  if (!current || current.kind !== "balance") return;
  clearTimeout(current.timer);
  current = null;
  closeModal();
  $("bal-refresh").classList.remove("spin");
  if (m.ok && m.currentPesewas != null) {
    localStorage.setItem("transpay.ussdBalance", JSON.stringify({ current: m.currentPesewas, at: m.at || Date.now() }));
    updateBalance();
  } else {
    $("bal-error").textContent = "Couldn't check balance: " + (m.reason || "unknown problem");
  }
}

// ---------------- PIN (typed each time, sealed for this one request) ----------------
// Same as the paired phone: key = HMAC-SHA256(K, "pin|requestId|nonce"), AES-GCM, requestId as AAD,
// written as hex(iv) + ":" + hex(ciphertext).
async function sealPin(requestId, nonce, pin) {
  const hk = await crypto.subtle.importKey("raw", linkKey, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const raw = await crypto.subtle.sign("HMAC", hk, enc.encode(`pin|${requestId}|${nonce}`));
  const key = await aesKey(new Uint8Array(raw));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: enc.encode(requestId) }, key, enc.encode(pin));
  return hex(iv) + ":" + hex(ct);
}

function askPin(m) {
  const isBalance = current.kind === "balance";
  const fee = Number(m.feePesewas || 0);
  const expires = Date.now() + Math.min(Number(m.ttlMs || 60000), 60000) - 3000;
  const [pinLabel, pinInput] = input("MoMo PIN", { type: "password", inputmode: "numeric", maxlength: "6", autocomplete: "off" });
  const err = el("p", "error");
  const timer = el("p", "small");
  let answered = false;
  current.prompt = true;
  const answer = async (pin) => {
    if (answered) return;
    answered = true;
    if (current) current.prompt = false;
    clearInterval(pinTimer);
    const sealed = pin ? await sealPin(m.requestId, m.nonce, pin) : null;
    pinInput.value = "";
    await sendCmd({ t: "pinResponse", requestId: m.requestId, nonce: m.nonce, decision: sealed ? "APPROVED" : "REJECTED", ...(sealed ? { pin: sealed } : {}) })
      .catch((e) => console.warn(e));
    if (isBalance) closeModal(); else showProgress(sealed ? "PIN sent. Waiting for MTN" : "Cancelling");
  };
  const send = btn(isBalance ? "Check balance" : "Send PIN", null, () => {
    if (!/^\d{4,6}$/.test(pinInput.value)) { err.textContent = "Enter your 4–6 digit MoMo PIN."; return; }
    answer(pinInput.value);
  });
  if (isBalance && fee !== 0) { send.disabled = true; err.textContent = "A balance check should be free, so this can't be approved."; }
  openModal(el("h2", null, isBalance ? "Approve balance check" : "Approve payment"),
    el("p", null, isBalance ? "The server phone is checking your MoMo balance and needs your PIN."
      : "The server phone is sending your payment and needs your MoMo PIN."),
    el("p", "money-line", "Fee: " + ghs(fee)), pinLabel, err, timer,
    row(btn("Reject", "secondary", () => answer(null)), send));
  pinInput.focus();
  clearInterval(pinTimer);
  pinTimer = setInterval(() => {
    const left = Math.round((expires - Date.now()) / 1000);
    timer.textContent = `Expires in ${Math.max(left, 0)} s. Your PIN is never stored.`;
    if (left <= 0) answer(null);
  }, 500);
}

// ---------------- Send Cash ----------------
$("btn-send").onclick = () => { if (!current) showSendForm(); };

function showSendForm(prefill) {
  const [nl, name] = input("Recipient name", { maxlength: "40", autocomplete: "off" });
  const [pl, phone] = input("MTN number", { type: "tel", inputmode: "tel", maxlength: "16", autocomplete: "off", placeholder: "024 123 4567" });
  const [al, amount] = input("Amount (GHS)", { inputmode: "decimal", maxlength: "12", autocomplete: "off" });
  const [rl, ref] = input("Reference (optional)", { maxlength: "30", autocomplete: "off" });
  if (prefill) {
    name.value = prefill.name; phone.value = prefill.phone;
    amount.value = (prefill.amountPesewas / 100).toFixed(2); ref.value = prefill.reference || "";
  }
  const err = el("p", "error");
  const next = btn("Review", null, () => {
    const n = name.value.trim();
    const r = ref.value.trim();
    let p = phone.value.replace(/[\s()-]/g, "");
    if (p.startsWith("+233")) p = "0" + p.slice(4); else if (p.startsWith("233")) p = "0" + p.slice(3);
    const a = amount.value.trim().replace(/,/g, "");
    if (!n) { err.textContent = "Enter the recipient's name."; return; }
    if (!/^0\d{9}$/.test(p)) { err.textContent = "Enter a 10-digit Ghana number, e.g. 0241234567."; return; }
    if (!MTN_PREFIXES.includes(p.slice(0, 3))) { err.textContent = "Only MTN numbers can be sent to from here for now."; return; }
    if (!/^\d+(\.\d{1,2})?$/.test(a) || Number(a) <= 0) { err.textContent = "Enter an amount like 50 or 12.50."; return; }
    if (r && !/^[A-Za-z0-9 ]{1,30}$/.test(r)) { err.textContent = "Reference: letters, numbers and spaces only."; return; }
    const [c, f = ""] = a.split(".");
    showReview({ name: n, phone: p, amountPesewas: Number(c) * 100 + Number(f.padEnd(2, "0")), reference: r || null });
  });
  openModal(el("h2", null, "Send cash"), el("p", "small", "The server phone sends it from its MTN MoMo."),
    nl, pl, al, rl, err, row(btn("Cancel", "secondary", closeModal), next));
  name.focus();
}

function showReview(d) {
  openModal(el("h2", null, "Check before sending"),
    el("div", "kicker", "SEND"), el("div", "big-name", ghs(d.amountPesewas)),
    el("p", "money-line", `to ${d.name} · ${d.phone} (MTN)`),
    d.reference ? el("p", "small center", "Reference: " + d.reference) : el("span"),
    el("p", "small", "Next, the server phone dials MTN. You'll see the name MTN has for this number, then give your MoMo PIN."),
    row(btn("Edit", "secondary", () => showSendForm(d)), btn("Send", null, () => startSend(d))));
}

async function startSend(d) {
  const requestId = newId();
  current = { kind: "send", requestId, details: d,
    timer: setTimeout(() => finishSend({ ok: false, uncertain: true,
      reason: "No answer from the server phone. Check the server phone and the MTN SMS before trying again." }), SEND_TIMEOUT_MS) };
  showProgress("Sending to the server phone");
  try {
    await sendCmd({ t: "actionRequest", requestId, actionId: "send_cash", name: d.name, phone: d.phone, network: "MTN",
      amountPesewas: d.amountPesewas, ...(d.reference ? { reference: d.reference } : {}) });
  } catch (err) {
    console.warn(err);
    finishSend({ ok: false, reason: "Couldn't reach the server phone. Nothing was sent." });
  }
}

function showProgress(step) {
  if (!current || current.kind !== "send") return;
  const d = current.details;
  const bar = el("div", "progress");
  bar.append(el("div"));
  openModal(el("h2", null, "Sending " + ghs(d.amountPesewas)), el("p", "small", `to ${d.name} · ${d.phone}`), bar,
    el("p", null, step + "…"), el("p", "small", "Keep this page open."));
}

function askName(m) {
  const money = (k) => (m[k] != null && m[k] !== "" ? ghs(Number(m[k])) : null);
  let answered = false;
  current.prompt = true;
  const answer = async (yes) => {
    if (answered) return;
    answered = true;
    if (current) current.prompt = false;
    await sendCmd({ t: "confirmResponse", requestId: m.requestId, decision: yes ? "APPROVED" : "REJECTED" }).catch((e) => console.warn(e));
    showProgress(yes ? "Confirmed. Waiting for the PIN screen" : "Cancelling");
  };
  const amounts = [money("confirmAmountPesewas"), money("feePesewas") && "fee " + money("feePesewas"),
    money("totalPesewas") && "total " + money("totalPesewas")].filter(Boolean).join("  ·  ");
  openModal(el("h2", null, "Is this the right person?"), el("div", "kicker", "MTN SAYS THE NUMBER BELONGS TO"),
    el("div", "big-name", m.confirmName || "Unknown name"), el("p", "money-line", amounts),
    m.summaryText ? el("p", "small", "MTN: " + m.summaryText) : el("span"),
    el("p", "small", "Only send if the name is correct."),
    row(btn("Cancel", "secondary", () => answer(false)), btn("Yes, send", null, () => answer(true))));
}

function finishSend(m) {
  if (!current || current.kind !== "send") return;
  clearTimeout(current.timer);
  current = null;
  clearInterval(pinTimer);
  if (m.ok) {
    openModal(el("div", "ok-big", "✅"), el("h2", "center", "Sent"), el("p", "center", m.reason || "MTN confirmed the transfer."),
      m.transactionId ? el("p", "small center", "Transaction ID " + m.transactionId) : el("span"), row(btn("Done", null, closeModal)));
    if (m.balancePesewas != null) {
      localStorage.setItem("transpay.ussdBalance", JSON.stringify({ current: m.balancePesewas, at: m.at || Date.now() }));
      updateBalance();
    }
  } else {
    openModal(el("div", "ok-big", m.uncertain ? "⚠️" : "✖"), el("h2", "center", m.uncertain ? "Not sure it went through" : "Not sent"),
      el("p", "center", m.reason || "The server phone couldn't send it."), row(btn("OK", null, closeModal)));
  }
}

refreshInstallButtons();
start().catch((err) => { console.error(err); show("screen-none"); });
