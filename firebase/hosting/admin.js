// TransPay admin: review scam warnings shared from the app (Learn & Warn).
// Every user-supplied value is inserted with textContent, never as HTML.
// Permissions are enforced by firestore.rules; this page only offers the buttons.

import { initializeApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import {
  getAuth, onAuthStateChanged, signInWithEmailAndPassword, signOut
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import {
  getFirestore, collection, query, where, orderBy, limit, getDocs, getDoc, doc,
  updateDoc, deleteDoc, serverTimestamp
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-firestore.js";

const $ = (id) => document.getElementById(id);
const show = (el, yes) => el.classList.toggle("hidden", !yes);

const config = window.TRANSPAY_FIREBASE_CONFIG;
if (!config) {
  show($("config-missing"), true);
  throw new Error("No Firebase config");
}

const app = initializeApp(config);
const auth = getAuth(app);
const db = getFirestore(app);

const REJECT_REASONS = [
  "Not about a scam",
  "Contains personal details",
  "Abusive or offensive",
  "Can't be understood",
  "Duplicate"
];

let currentTab = "pending";
let me = null;

// ---------------- sign-in ----------------

$("signin-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("signin-error").textContent = "";
  try {
    await signInWithEmailAndPassword(auth, $("email").value.trim(), $("password").value);
    $("password").value = "";
  } catch (err) {
    $("signin-error").textContent = "Sign-in failed. Check the email and password.";
  }
});

$("signout-2").addEventListener("click", () => signOut(auth));

onAuthStateChanged(auth, async (user) => {
  me = user;
  const who = $("who");
  who.replaceChildren();
  show($("signin"), !user);
  show($("not-admin"), false);
  show($("admin"), false);
  if (!user) return;

  const email = document.createElement("span");
  email.textContent = user.email || "signed in";
  const out = document.createElement("button");
  out.className = "secondary small";
  out.textContent = "Sign out";
  out.addEventListener("click", () => signOut(auth));
  who.append(email, out);

  let isAdmin = false;
  try {
    isAdmin = (await getDoc(doc(db, "admins", user.uid))).exists();
  } catch (_) { isAdmin = false; }

  if (!isAdmin) {
    $("my-uid").textContent = user.uid;
    show($("not-admin"), true);
    return;
  }
  show($("admin"), true);
  load();
});

// ---------------- tabs ----------------

document.querySelectorAll(".tab").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".tab").forEach((b) => b.classList.toggle("active", b === btn));
    currentTab = btn.dataset.tab;
    load();
  });
});
$("refresh").addEventListener("click", () => load());

async function postsWithStatus(status, orderField, dir) {
  const q = query(collection(db, "posts"), where("status", "==", status), orderBy(orderField, dir), limit(100));
  return (await getDocs(q)).docs.map((d) => ({ id: d.id, ...d.data() }));
}

async function reportedPosts() {
  const reports = (await getDocs(query(collection(db, "reports"), limit(500)))).docs.map((d) => ({ id: d.id, ...d.data() }));
  const byPost = new Map();
  for (const r of reports) {
    if (!byPost.has(r.postId)) byPost.set(r.postId, []);
    byPost.get(r.postId).push(r);
  }
  const posts = [];
  for (const [postId, list] of byPost) {
    const snap = await getDoc(doc(db, "posts", postId));
    if (snap.exists() && snap.data().status === "published") posts.push({ id: postId, ...snap.data(), _reports: list });
  }
  return posts;
}

async function load() {
  const list = $("list");
  list.replaceChildren();
  $("status").textContent = "Loading...";
  try {
    const [pending, reported] = await Promise.all([
      postsWithStatus("pending", "createdAt", "asc"),
      reportedPosts()
    ]);
    $("count-pending").textContent = String(pending.length);
    $("count-reported").textContent = String(reported.length);

    let items;
    if (currentTab === "pending") items = pending;
    else if (currentTab === "reported") items = reported;
    else if (currentTab === "published") items = await postsWithStatus("published", "reviewedAt", "desc");
    else items = [
      ...(await postsWithStatus("rejected", "reviewedAt", "desc")),
      ...(await postsWithStatus("unpublished", "reviewedAt", "desc"))
    ];

    $("status").textContent = items.length ? "" : "Nothing here.";
    for (const p of items) list.append(renderItem(p));
  } catch (err) {
    console.error(err);
    const code = (err && err.code) ? ` (${err.code})` : "";
    $("status").textContent = (err && err.code === "failed-precondition")
      ? "The database is still preparing its lists (indexes). Try Refresh in a few minutes."
      : "Couldn't load" + code + ". Try Refresh.";
  }
}

// ---------------- items ----------------

function fmt(ts) {
  return ts && ts.toDate ? ts.toDate().toLocaleString() : "";
}

function button(label, cls, onClick) {
  const b = document.createElement("button");
  b.textContent = label;
  if (cls) b.className = cls;
  b.addEventListener("click", onClick);
  return b;
}

function renderItem(p) {
  const node = document.getElementById("item-template").content.firstElementChild.cloneNode(true);
  const who = [p.firstName || "A TransPay user", p.area].filter(Boolean).join(", ");
  node.querySelector(".meta").textContent =
    `${who} · sent ${fmt(p.createdAt)}` + (p.reviewedAt ? ` · reviewed ${fmt(p.reviewedAt)}` : "") +
    (p.rejectReason ? ` · reason: ${p.rejectReason}` : "");
  node.querySelector(".text").textContent = p.text || "(voice only)";
  const editor = node.querySelector(".editor");
  editor.value = p.text || "";

  if (p.hasAudio) {
    const holder = node.querySelector(".audio");
    holder.append(button(`Load voice (${p.audioDurationSec || "?"}s)`, "secondary small", async (e) => {
      e.target.disabled = true;
      try {
        const snap = await getDoc(doc(db, "postAudio", p.id));
        const bytes = snap.exists() ? snap.data().audio.toUint8Array() : null;
        if (!bytes) { e.target.textContent = "No recording found"; return; }
        const audio = document.createElement("audio");
        audio.controls = true;
        audio.src = URL.createObjectURL(new Blob([bytes], { type: "audio/mp4" }));
        holder.replaceChildren(audio);
      } catch (_) { e.target.textContent = "Couldn't load the recording"; }
    }));
  }

  if (p._reports) {
    node.querySelector(".reports").textContent =
      `Reported ${p._reports.length} time(s): ` + [...new Set(p._reports.map((r) => r.reason))].join(", ");
  }

  const actions = node.querySelector(".actions");
  const review = (status, extra = {}) => updateDoc(doc(db, "posts", p.id), {
    status, reviewedAt: serverTimestamp(), reviewedBy: me.uid, ...extra
  }).then(load).catch(() => alert("That change wasn't allowed or failed. Try again."));

  if (p.status === "pending" || p.status === "rejected" || p.status === "unpublished") {
    actions.append(button("Approve", "", () => review("published", { text: p.text || "" })));
    actions.append(button("Edit, then approve", "secondary", (e) => {
      if (editor.classList.contains("hidden")) {
        editor.classList.remove("hidden");
        e.target.textContent = "Save and approve";
      } else {
        review("published", { text: editor.value.slice(0, 1000) });
      }
    }));
  }
  if (p.status === "pending") {
    const select = document.createElement("select");
    for (const r of REJECT_REASONS) {
      const o = document.createElement("option");
      o.value = r; o.textContent = r;
      select.append(o);
    }
    actions.append(select);
    actions.append(button("Reject", "danger", () => review("rejected", { text: p.text || "", rejectReason: select.value })));
  }
  if (p.status === "published") {
    actions.append(button("Unpublish", "danger", () => review("unpublished", { text: p.text || "", rejectReason: "Removed after review" })));
    if (p._reports) {
      actions.append(button("Keep it (clear reports)", "secondary", async () => {
        for (const r of p._reports) { try { await deleteDoc(doc(db, "reports", r.id)); } catch (_) {} }
        load();
      }));
    }
  }
  return node;
}
