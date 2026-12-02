import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { broadcastRoutes } from "../src/routes/broadcasts.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

test("broadcast reactions, pin/unpin, sent text edit, and delete cascade work end-to-end", async () => {
  await isolatedD1(async ({ db }) => {
    await db
      .prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)")
      .bind(OWNER_EMAIL, OWNER_EMAIL, Date.now())
      .run();

    const activeUser = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true };
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("user", activeUser);
      await next();
    });
    app.route("/api/broadcasts", broadcastRoutes);

    const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL };
    const req = (path, init = {}) => app.fetch(new Request("https://example.test" + path, init), env, {});

    // Create two broadcasts
    const res1 = await req("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ title: "", message: "First post" }),
    });
    assert.equal(res1.status, 201);
    const id1 = (await res1.json()).data.id;

    const res2 = await req("/api/broadcasts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ title: "", message: "Second post" }),
    });
    assert.equal(res2.status, 201);
    const id2 = (await res2.json()).data.id;

    // Student cannot edit or pin
    activeUser.uid = "student-1";
    activeUser.email = "student1@eve.test";
    activeUser.isAdmin = false;

    const studentEdit = await req(`/api/broadcasts/${id1}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ message: "Hacked" }),
    });
    assert.equal(studentEdit.status, 403);

    const studentPin = await req(`/api/broadcasts/${id1}/pin`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pinned: true }),
    });
    assert.equal(studentPin.status, 403);

    // Student reacts ❤️ on id1, then switches to 🔥, then student-2 also reacts 🔥
    const react1 = await req(`/api/broadcasts/${id1}/react`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ emoji: "❤️" }),
    });
    assert.equal(react1.status, 200);
    const r1Json = await react1.json();
    assert.equal(r1Json.data.myReaction, "❤️");
    assert.deepEqual(r1Json.data.reactions, { "❤️": 1 });

    const reactSwitch = await req(`/api/broadcasts/${id1}/react`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ emoji: "🔥" }),
    });
    assert.equal(reactSwitch.status, 200);
    assert.deepEqual((await reactSwitch.json()).data.reactions, { "🔥": 1 });

    activeUser.uid = "student-2";
    activeUser.email = "student2@eve.test";
    const react2 = await req(`/api/broadcasts/${id1}/react`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ emoji: "🔥" }),
    });
    assert.equal(react2.status, 200);
    assert.deepEqual((await react2.json()).data.reactions, { "🔥": 2 });

    // Toggle off student-2's reaction
    const reactOff = await req(`/api/broadcasts/${id1}/react`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ emoji: "🔥" }),
    });
    assert.equal(reactOff.status, 200);
    const rOffJson = await reactOff.json();
    assert.equal(rOffJson.data.myReaction, "");
    assert.deepEqual(rOffJson.data.reactions, { "🔥": 1 });

    // Owner edits sent text broadcast & pins id1, then pins id2 (should unpin id1)
    activeUser.uid = "owner-1";
    activeUser.email = OWNER_EMAIL;
    activeUser.isAdmin = true;

    const editRes = await req(`/api/broadcasts/${id1}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ message: "First post (edited)" }),
    });
    assert.equal(editRes.status, 200);
    assert.equal((await editRes.json()).data.message, "First post (edited)");

    const pin1 = await req(`/api/broadcasts/${id1}/pin`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pinned: true }),
    });
    assert.equal(pin1.status, 200);
    assert.equal((await pin1.json()).data.isPinned, true);

    const pin2 = await req(`/api/broadcasts/${id2}/pin`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pinned: true }),
    });
    assert.equal(pin2.status, 200);
    assert.equal((await pin2.json()).data.isPinned, true);

    // Student GET sees edited message, id2 pinned, id1 unpinned, and student-1's 🔥 reaction
    activeUser.uid = "student-1";
    activeUser.email = "student1@eve.test";
    activeUser.isAdmin = false;
    const listRes = await req("/api/broadcasts");
    assert.equal(listRes.status, 200);
    const list = (await listRes.json()).data;
    const item1 = list.find((x) => x.id === id1);
    const item2 = list.find((x) => x.id === id2);
    assert.equal(item1.message, "First post (edited)");
    assert.equal(item1.isPinned, false);
    assert.deepEqual(item1.reactions, { "🔥": 1 });
    assert.equal(item1.myReaction, "🔥");
    assert.equal(item2.isPinned, true);

    // Admin deletes id1 and reactions cascade
    activeUser.uid = "owner-1";
    activeUser.email = OWNER_EMAIL;
    activeUser.isAdmin = true;
    const del1 = await req(`/api/broadcasts/${id1}`, { method: "DELETE" });
    assert.equal(del1.status, 200);
    const remainingReactions = await db
      .prepare("SELECT COUNT(*) as c FROM broadcast_reactions WHERE broadcast_id = ?")
      .bind(id1)
      .first();
    assert.equal(Number(remainingReactions.c), 0);
  });
});
