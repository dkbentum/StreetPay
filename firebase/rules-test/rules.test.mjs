// Firestore security-rule tests for Learn & Warn. Run with the local emulator:
//   firebase emulators:exec --only firestore --project demo-transpay "npm test"   (from firebase/rules-test)
import { test, before, after, beforeEach } from "node:test";
import { readFileSync } from "node:fs";
import { initializeTestEnvironment, assertSucceeds, assertFails } from "@firebase/rules-unit-testing";
import {
  doc, setDoc, getDoc, getDocs, updateDoc, deleteDoc, writeBatch, collection, query, where, serverTimestamp, Bytes
} from "firebase/firestore";

let env;

before(async () => {
  env = await initializeTestEnvironment({
    projectId: "demo-transpay",
    firestore: { rules: readFileSync("../firestore.rules", "utf8"), host: "127.0.0.1", port: 8085 }
  });
});
after(async () => { await env.cleanup(); });
beforeEach(async () => {
  await env.clearFirestore();
  await env.withSecurityRulesDisabled(async (ctx) => {
    await setDoc(doc(ctx.firestore(), "admins", "admin1"), { name: "Owner" });
  });
});

const db = (uid) => env.authenticatedContext(uid).firestore();

/** What the app does: post + quota record in one atomic write. */
function newPost(fs, uid, id, { status = "pending", text = "Fake agent asked for my PIN", count = 1, withQuota = true, audio = null } = {}) {
  const b = writeBatch(fs);
  b.set(doc(fs, "posts", id), {
    authorUid: uid, status, text, hasAudio: audio != null, audioDurationSec: audio ? 10 : 0, createdAt: serverTimestamp()
  });
  if (audio) b.set(doc(fs, "postAudio", id), { authorUid: uid, audio });
  if (withQuota) b.set(doc(fs, "userQuota", uid), { windowStart: serverTimestamp(), count, lastPostId: id });
  return b.commit();
}

test("a user can share a warning as pending, with the quota record", async () => {
  await assertSucceeds(newPost(db("u1"), "u1", "p1"));
});

test("a user can't publish their own warning or skip the quota record", async () => {
  await assertFails(newPost(db("u1"), "u1", "p1", { status: "published" }));
  await assertFails(newPost(db("u1"), "u1", "p2", { withQuota: false }));
  await assertFails(newPost(db("u1"), "u2", "p3")); // pretending to be someone else
});

test("signed-out visitors can't do anything", async () => {
  const anon = env.unauthenticatedContext().firestore();
  await assertFails(getDoc(doc(anon, "health", "ping")));
  await assertFails(setDoc(doc(anon, "posts", "x"), { status: "pending" }));
});

test("pending warnings are hidden from others; published ones are visible", async () => {
  await newPost(db("u1"), "u1", "p1");
  await assertSucceeds(getDoc(doc(db("u1"), "posts", "p1")));        // author
  await assertFails(getDoc(doc(db("u2"), "posts", "p1")));           // someone else
  await assertSucceeds(getDoc(doc(db("admin1"), "posts", "p1")));    // admin
  await env.withSecurityRulesDisabled((c) => updateDoc(doc(c.firestore(), "posts", "p1"), { status: "published" }));
  await assertSucceeds(getDoc(doc(db("u2"), "posts", "p1")));
  await assertSucceeds(getDocs(query(collection(db("u2"), "posts"), where("status", "==", "published"))));
  await assertFails(getDocs(collection(db("u2"), "posts")));          // can't list everything
});

test("only admins can approve or reject", async () => {
  await newPost(db("u1"), "u1", "p1");
  const review = (fs, uid, status) => updateDoc(doc(fs, "posts", "p1"), {
    status, reviewedAt: serverTimestamp(), reviewedBy: uid
  });
  await assertFails(review(db("u1"), "u1", "published"));
  await assertFails(review(db("u2"), "u2", "published"));
  await assertSucceeds(review(db("admin1"), "admin1", "published"));
  await assertFails(updateDoc(doc(db("admin1"), "posts", "p1"), { authorUid: "someone", reviewedAt: serverTimestamp(), reviewedBy: "admin1" }));
});

test("nobody can make themselves an admin", async () => {
  await assertFails(setDoc(doc(db("u1"), "admins", "u1"), { name: "me" }));
  await assertSucceeds(getDoc(doc(db("admin1"), "admins", "admin1")));
  await assertFails(getDoc(doc(db("u1"), "admins", "admin1")));
});

test("at most 3 warnings per phone per day", async () => {
  const fs = db("u1");
  await assertSucceeds(newPost(fs, "u1", "p1", { count: 1 }));
  // following posts in the same window keep windowStart and add 1
  const next = async (id, count) => {
    const q = (await getDoc(doc(fs, "userQuota", "u1"))).data();
    const b = writeBatch(fs);
    b.set(doc(fs, "posts", id), { authorUid: "u1", status: "pending", text: "t", hasAudio: false, audioDurationSec: 0, createdAt: serverTimestamp() });
    b.set(doc(fs, "userQuota", "u1"), { windowStart: q.windowStart, count, lastPostId: id });
    return b.commit();
  };
  await assertSucceeds(next("p2", 2));
  await assertSucceeds(next("p3", 3));
  await assertFails(next("p4", 4));
  await assertFails(newPost(fs, "u1", "p5", { count: 1 })); // can't reset the window early
});

test("text and audio size limits", async () => {
  await assertFails(newPost(db("u1"), "u1", "p1", { text: "x".repeat(1001) }));
  await assertSucceeds(newPost(db("u2"), "u2", "p2", { audio: Bytes.fromUint8Array(new Uint8Array(200000)) }));
  await assertFails(newPost(db("u3"), "u3", "p3", { audio: Bytes.fromUint8Array(new Uint8Array(300001)) }));
});

test("reports: one per phone per published post, readable by admins only", async () => {
  await newPost(db("u1"), "u1", "p1");
  const report = (uid, postId) => setDoc(doc(db(uid), "reports", `${postId}_${uid}`), {
    postId, reporterUid: uid, reason: "False", createdAt: serverTimestamp()
  });
  await assertFails(report("u2", "p1")); // not published yet
  await env.withSecurityRulesDisabled((c) => updateDoc(doc(c.firestore(), "posts", "p1"), { status: "published" }));
  await assertSucceeds(report("u2", "p1"));
  await assertFails(report("u2", "p1")); // second report from the same phone
  await assertFails(getDoc(doc(db("u2"), "reports", "p1_u2")));
  await assertSucceeds(getDoc(doc(db("admin1"), "reports", "p1_u2")));
});

// ---------- Linked web devices ----------

async function linkWithDevice() {
  await assertSucceeds(setDoc(doc(db("server"), "links", "s1"), { ownerUid: "server", createdAt: serverTimestamp() }));
  await env.withSecurityRulesDisabled(async (c) => {
    await setDoc(doc(c.firestore(), "links", "s1", "tx", "t1"), { at: 1, seen: false, seenAt: 0, seenBy: "server", c: "x", v: 1 });
  });
}

test("links: only the server phone owns its link; nobody can claim someone else's", async () => {
  await assertFails(setDoc(doc(db("evil"), "links", "s1"), { ownerUid: "server", createdAt: serverTimestamp() }));
  await linkWithDevice();
  await assertFails(updateDoc(doc(db("evil"), "links", "s1"), { ownerUid: "evil" }));
});

test("links: a browser can ask to link only for itself; it can't approve itself", async () => {
  await linkWithDevice();
  const req = (uid, asUid) => setDoc(doc(db(asUid), "links", "s1", "requests", uid), { name: "iPhone", proof: "p", createdAt: serverTimestamp() });
  await assertSucceeds(req("web1", "web1"));
  await assertFails(req("web2", "web1"));
  await assertFails(setDoc(doc(db("web1"), "links", "s1", "devices", "web1"), { status: "approved" }));
  await assertSucceeds(getDoc(doc(db("server"), "links", "s1", "requests", "web1")));
  await assertFails(getDoc(doc(db("web2"), "links", "s1", "requests", "web1")));
});

test("links: only approved devices read the feed, and may only change the seen flag", async () => {
  await linkWithDevice();
  const tx = (uid) => doc(db(uid), "links", "s1", "tx", "t1");
  await assertFails(getDoc(tx("web1")));                       // not approved yet
  await assertSucceeds(setDoc(doc(db("server"), "links", "s1", "devices", "web1"), { status: "approved", wrappedKey: "w", keyVersion: 1 }));
  await assertSucceeds(getDoc(tx("web1")));
  await assertFails(getDoc(tx("web2")));                       // another browser
  await assertSucceeds(updateDoc(tx("web1"), { seen: true, seenAt: 5, seenBy: "web1" }));
  await assertFails(updateDoc(tx("web1"), { seen: false, seenAt: 6, seenBy: "server" })); // can't pretend
  await assertFails(updateDoc(tx("web1"), { c: "changed" }));  // can't touch the payment
  await assertFails(setDoc(doc(db("web1"), "links", "s1", "tx", "t2"), { at: 1 }));
  // removed: no more access; a device may unlink itself
  await assertSucceeds(deleteDoc(doc(db("web1"), "links", "s1", "devices", "web1")));
  await assertFails(getDoc(tx("web1")));
});

test("links: approved devices send commands as themselves; only the server reads them", async () => {
  await linkWithDevice();
  const cmd = (as, by) => setDoc(doc(db(as), "links", "s1", "cmds", "c-" + as + by), { by, c: "x", createdAt: serverTimestamp() });
  await assertFails(cmd("web1", "web1"));                       // not approved yet
  await assertSucceeds(setDoc(doc(db("server"), "links", "s1", "devices", "web1"), { status: "approved", wrappedKey: "w", keyVersion: 1 }));
  await assertSucceeds(cmd("web1", "web1"));
  await assertFails(cmd("web1", "web2"));                       // can't pretend to be another device
  await assertFails(getDoc(doc(db("web1"), "links", "s1", "cmds", "c-web1web1")));
  await assertSucceeds(getDoc(doc(db("server"), "links", "s1", "cmds", "c-web1web1")));
});

test("links: each device reads only its own inbox; only the server writes to it", async () => {
  await linkWithDevice();
  const inbox = (as, dev) => doc(db(as), "links", "s1", "devices", dev, "inbox", "m1");
  await assertSucceeds(setDoc(inbox("server", "web1"), { c: "x", createdAt: serverTimestamp() }));
  await assertFails(setDoc(inbox("web1", "web1"), { c: "x", createdAt: serverTimestamp() }));
  await assertSucceeds(getDoc(inbox("web1", "web1")));
  await assertFails(getDoc(inbox("web2", "web1")));
  await assertSucceeds(deleteDoc(inbox("web1", "web1")));
});
