import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { Hono } from "hono";
import { decodeBase64Bounded, examRoutes } from "../src/routes/exams.ts";
import { telegramMiniAppApi } from "../src/routes/telegramMiniApp.ts";
import { telegramWebhookRoutes } from "../src/routes/telegramWebhook.ts";
import workerModule from "../src/index.ts";
import { isAllowlistedOfficialHost, resetGeminiFailoverStateForTests } from "../src/services/adminAiCopilot.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const worker = workerModule.default || workerModule;

const OWNER_EMAIL = "owner@eve.test";
const TG_OWNER_ID = 987654321;
const BOT_TOKEN = "123456:TEST_BOT_TOKEN";
const WEBHOOK_SECRET = "test-webhook-secret";
const SAMPLE_PDF_BYTES = new TextEncoder().encode(
  "%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%%EOF\n"
);

async function buildInitData(botToken, tgUserId, nowSec = Math.floor(Date.now() / 1000)) {
  const userJson = JSON.stringify({ id: tgUserId, username: "owner", first_name: "Eve" });
  const pairs = [
    ["auth_date", String(nowSec)],
    ["user", userJson],
  ].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0));
  const dataCheckString = pairs.map(([k, v]) => `${k}=${v}`).join("\n");
  const enc = new TextEncoder();
  const webAppKey = await crypto.subtle.importKey(
    "raw",
    enc.encode("WebAppData"),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const secretBytes = await crypto.subtle.sign("HMAC", webAppKey, enc.encode(botToken));
  const dataKey = await crypto.subtle.importKey(
    "raw",
    secretBytes,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sigBytes = await crypto.subtle.sign("HMAC", dataKey, enc.encode(dataCheckString));
  const hash = Array.from(new Uint8Array(sigBytes))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
  const params = new URLSearchParams(pairs);
  params.set("hash", hash);
  return params.toString();
}

function makeGateRejectFetch(classification, extraHandler) {
  return async (url, init) => {
    const s = String(url);
    if (s.includes("generativelanguage.googleapis.com")) {
      if (s.includes("/upload/v1beta/files")) {
        return new Response(
          JSON.stringify({
            file: {
              name: "files/reject_test",
              uri: "https://generativelanguage.googleapis.com/v1beta/files/reject_test",
              mimeType: "application/pdf",
              state: "ACTIVE",
            },
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      if (s.includes(":generateContent")) {
        return new Response(
          JSON.stringify({
            candidates: [{ content: { parts: [{ text: JSON.stringify(classification) }] } }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      if (init?.method === "DELETE") {
        return new Response("{}", { status: 200 });
      }
    }
    if (extraHandler) return extraHandler(url, init);
    return new Response("unexpected", { status: 500 });
  };
}

test("Pack22_R2_decodeBase64BoundedDecodesStrictlyWithoutAtob", () => {
  const b64 = Buffer.from(SAMPLE_PDF_BYTES).toString("base64");
  const ok = decodeBase64Bounded(b64, 1024);
  assert.equal(ok.ok, true);
  assert.deepEqual(ok.bytes, SAMPLE_PDF_BYTES);

  const okWithPrefixAndWs = decodeBase64Bounded(`  data:application/pdf;base64,\n${b64.slice(0, 12)}\r\n${b64.slice(12)}  `, 1024);
  assert.equal(okWithPrefixAndWs.ok, true);
  assert.deepEqual(okWithPrefixAndWs.bytes, SAMPLE_PDF_BYTES);

  assert.equal(decodeBase64Bounded("not!valid!base64", 1024).ok, false);
  assert.equal(decodeBase64Bounded("abc", 1024).ok, false);
  assert.equal(decodeBase64Bounded(b64, 8).ok, false, "Must reject payload exceeding maxBytes");
  assert.equal(decodeBase64Bounded("====", 1024).ok, false);
});

test("Pack22_R2_all4SyllabusPathsRejectUnverifiedOrNonOfficialPdfs", async (t) => {
  const { d1, sqlite } = isolatedD1();
  const now = Date.now();
  sqlite.prepare("INSERT INTO admins (email, created_at) VALUES (?, ?)").run(OWNER_EMAIL, now);
  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at) VALUES (?, ?, 'Teaching', 180, 150, ?, ?, 1024, ?)"
    )
    .run("ex_src", "RPSC Assistant Professor Sanskrit", "/api/exams/ex_src/syllabus?k=syllabi%2Funverified.pdf&v=1", "unverified.pdf", now);
  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count, parent_exam_id) VALUES (?, ?, 'Teaching', 180, 150, ?)"
    )
    .run("ex_sub", "Sanskrit Paper I", "ex_src");
  sqlite
    .prepare(
      "INSERT INTO exams (id, exam_name, category, time_limit_minutes, question_count) VALUES (?, ?, 'Teaching', 180, 150)"
    )
    .run("ex_dst", "Destination Exam");

  const env = {
    DB: d1,
    OWNER_EMAILS: OWNER_EMAIL,
    GEMINI_API_KEY_1: "test-pack22-key",
    TELEGRAM_BOT_TOKEN: BOT_TOKEN,
    TELEGRAM_OWNER_ID: String(TG_OWNER_ID),
    TELEGRAM_WEBHOOK_SECRET: WEBHOOK_SECRET,
    TELEGRAM_MEDIA_CHANNEL_ID: "-1001",
  };

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("user", { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true });
    await next();
  });
  app.route("/api/exams", examRoutes);
  app.route("/api/telegram/miniapp", telegramMiniAppApi);
  app.route("/api/telegram/webhook", telegramWebhookRoutes);

  const nonSyllabusClassification = {
    doc_type: "press_note",
    is_original_govt_document: true,
    has_third_party_branding: false,
    page1_heading: "Press Note Regarding Interview Dates",
    board: "RPSC",
    post: "",
    level: "",
    subject: "",
    paper: "",
    advt_no: "",
    issue_date: "",
    cycle_year: 2025,
    syllabus_pages: [0, 0],
    topic_samples: [],
  };

  const tgMessages = [];
  let tgUploadCalled = false;
  resetGeminiFailoverStateForTests();
  t.mock.method(
    globalThis,
    "fetch",
    makeGateRejectFetch(nonSyllabusClassification, async (url, init) => {
      const s = String(url);
      if (s.includes("api.telegram.org/bot") && s.includes("/sendDocument")) {
        tgUploadCalled = true;
        return new Response(JSON.stringify({ ok: true, result: { message_id: 1, document: { file_id: "F1" } } }), { status: 200 });
      }
      if (s.includes("api.telegram.org/bot") && s.includes("/getFile")) {
        return new Response(JSON.stringify({ ok: true, result: { file_path: "documents/bad.pdf" } }), { status: 200 });
      }
      if (s.includes("api.telegram.org/file/bot")) {
        return new Response(SAMPLE_PDF_BYTES, { status: 200, headers: { "Content-Type": "application/pdf" } });
      }
      if (s.includes("api.telegram.org/bot") && s.includes("/sendMessage")) {
        tgMessages.push(JSON.parse(String(init?.body || "{}")).text || "");
        return new Response(JSON.stringify({ ok: true, result: { message_id: 2 } }), { status: 200 });
      }
      return new Response("unexpected", { status: 500 });
    })
  );

  // 1. telegramMiniApp.ts POST /exams/:id/syllabus rejects non-official PDF (both JSON base64 & raw binary)
  const initData = await buildInitData(BOT_TOKEN, TG_OWNER_ID);
  const miniJsonRes = await app.fetch(
    new Request("https://eve.test/api/telegram/miniapp/exams/ex_dst/syllabus", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Telegram-Init-Data": initData,
      },
      body: JSON.stringify({
        base64: Buffer.from(SAMPLE_PDF_BYTES).toString("base64"),
        fileName: "press.pdf",
      }),
    }),
    env,
    {}
  );
  assert.equal(miniJsonRes.status, 400);
  assert.equal((await miniJsonRes.json()).code, "DOC_GATE_REJECTED");

  const miniBinRes = await app.fetch(
    new Request("https://eve.test/api/telegram/miniapp/exams/ex_dst/syllabus", {
      method: "POST",
      headers: {
        "Content-Type": "application/pdf",
        "x-file-name": "press_bin.pdf",
        "X-Telegram-Init-Data": initData,
      },
      body: SAMPLE_PDF_BYTES,
    }),
    env,
    {}
  );
  assert.equal(miniBinRes.status, 400);
  assert.equal((await miniBinRes.json()).code, "DOC_GATE_REJECTED");

  // 2. telegramWebhook.ts /syllabus rejects non-official PDF
  const hookRes = await app.fetch(
    new Request("https://eve.test/api/telegram/webhook", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Telegram-Bot-Api-Secret-Token": WEBHOOK_SECRET,
      },
      body: JSON.stringify({
        update_id: 220001,
        message: {
          from: { id: TG_OWNER_ID, first_name: "Owner" },
          chat: { id: TG_OWNER_ID, type: "private" },
          caption: "/syllabus Destination Exam",
          document: { file_id: "tg_bad_doc", file_name: "notice.pdf" },
        },
      }),
    }),
    env,
    {}
  );
  assert.equal(hookRes.status, 200);
  assert.equal((await hookRes.json()).rejected, true);
  assert.ok(tgMessages.some((m) => m.toLowerCase().includes("rejected by official gatekeeper")));
  assert.equal(tgUploadCalled, false, "Rejected PDF must never be uploaded to Media Vault");

  // 3. exams.ts POST /:id/syllabus/share-sub-exams rejects unverified parent syllabus
  const shareRes = await app.fetch(
    new Request("https://eve.test/api/exams/ex_src/syllabus/share-sub-exams", { method: "POST" }),
    env,
    {}
  );
  assert.equal(shareRes.status, 400);
  assert.equal((await shareRes.json()).code, "DOC_GATE_REQUIRED");

  // 4. exams.ts POST /:id/syllabus/reassign rejects unverified source syllabus
  const reassignRes = await app.fetch(
    new Request("https://eve.test/api/exams/ex_src/syllabus/reassign", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        targetExamId: "ex_dst",
        expectedSyllabusUrl: "/api/exams/ex_src/syllabus?k=syllabi%2Funverified.pdf&v=1",
        expectedSyllabusFileName: "unverified.pdf",
      }),
    }),
    env,
    {}
  );
  assert.equal(reassignRes.status, 400);
  assert.equal((await reassignRes.json()).code, "DOC_GATE_REQUIRED");

  // Ensure destination and sub-exam remain completely untouched
  assert.equal(sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = 'ex_dst'").get().syllabus_url || "", "");
  assert.equal(sqlite.prepare("SELECT syllabus_url FROM exams WHERE id = 'ex_sub'").get().syllabus_url || "", "");
  resetGeminiFailoverStateForTests();
  sqlite.close();
});

test("Pack22_R3_scheduledPromotesDueRoomMessagesAndPrunesExpiredRateLimits", async () => {
  const { d1, sqlite } = isolatedD1();
  const nowMs = 1_774_000_000_000;
  const nowSec = Math.floor(nowMs / 1000);

  sqlite
    .prepare("INSERT OR IGNORE INTO eve_rooms (id, slug, room_type, title, created_at, updated_at) VALUES ('announcements', 'announcements', 'channel', 'Announcements', ?, ?)")
    .run(nowMs - 60_000, nowMs - 60_000);
  sqlite
    .prepare(
      "INSERT INTO eve_room_messages (room_id, sender_uid, sender_name, text, media_type, is_silent, status, scheduled_at, created_at) VALUES ('announcements', 'admin', 'Admin', 'Due msg', '', 1, 'scheduled', ?, ?)"
    )
    .run(nowMs - 10_000, nowMs - 60_000);
  sqlite
    .prepare(
      "INSERT INTO eve_room_messages (room_id, sender_uid, sender_name, text, media_type, is_silent, status, scheduled_at, created_at) VALUES ('announcements', 'admin', 'Admin', 'Future msg', '', 1, 'scheduled', ?, ?)"
    )
    .run(nowMs + 60_000, nowMs - 60_000);

  sqlite.prepare("INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 5, ?)").run("ip:expired", nowSec - 5);
  sqlite.prepare("INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 2, ?)").run("ip:exact", nowSec);
  sqlite.prepare("INSERT INTO rate_limits (key, count, reset_at) VALUES (?, 1, ?)").run("ip:active", nowSec + 60);

  const waits = [];
  worker.scheduled(
    { scheduledTime: nowMs, cron: "*/5 * * * *" },
    { DB: d1 },
    { waitUntil: (p) => waits.push(p) }
  );
  assert.equal(waits.length, 2);
  await Promise.all(waits);

  const dueRow = sqlite.prepare("SELECT status FROM eve_room_messages WHERE text = 'Due msg'").get();
  const futureRow = sqlite.prepare("SELECT status FROM eve_room_messages WHERE text = 'Future msg'").get();
  assert.equal(dueRow.status, "sent");
  assert.equal(futureRow.status, "scheduled");

  const remainingKeys = sqlite.prepare("SELECT key FROM rate_limits ORDER BY key").all().map((r) => r.key);
  assert.deepEqual(remainingKeys, ["ip:active"]);
  sqlite.close();
});

test("Pack22_R4_diagReadOnlyTimingSafeKeyRestrictedAllowlistAndActiveModel", async () => {
  const { d1, sqlite } = isolatedD1();
  const executedSql = [];
  const trackingDb = {
    prepare(sql) {
      executedSql.push(sql);
      return d1.prepare(sql);
    },
    batch: (stmts) => d1.batch(stmts),
  };
  const env = { DB: trackingDb, FIREBASE_PROJECT_ID: "test-project", DIAGNOSTIC_KEY: "super-secret-diag-key-42" };

  const badRes = await worker.fetch(
    new Request("https://eve.test/api/diag/d1", { headers: { "X-Diagnostic-Key": "super-secret-diag-key-43" } }),
    env,
    {}
  );
  assert.equal(badRes.status, 401);

  const okRes = await worker.fetch(
    new Request("https://eve.test/api/diag/d1", { headers: { "X-Diagnostic-Key": env.DIAGNOSTIC_KEY } }),
    env,
    {}
  );
  assert.equal(okRes.status, 200);
  const okBody = await okRes.json();
  assert.equal(okBody.readOnlyTest, "PASS");
  assert.equal(okBody.mode, "read-only");
  assert.equal(executedSql.some((s) => /\b(INSERT|UPDATE|DELETE|ALTER|DROP)\b/i.test(s)), false, "diag/d1 must perform zero writes");

  const indexSrc = readFileSync(new URL("../src/index.ts", import.meta.url), "utf8");
  assert.ok(indexSrc.includes("timingSafeEqualStrings("));

  assert.equal(isAllowlistedOfficialHost("evilcollege.ac.in"), false);
  assert.equal(isAllowlistedOfficialHost("fakeuniversity.edu.in"), false);
  assert.equal(isAllowlistedOfficialHost("nta.ac.in"), true);
  assert.equal(isAllowlistedOfficialHost("jeeadv.ac.in"), true);
  assert.equal(isAllowlistedOfficialHost("rpsc.rajasthan.gov.in"), true);

  const mcpSrc = readFileSync(new URL("../src/mcp/mcpHandler.ts", import.meta.url), "utf8");
  assert.equal(mcpSrc.includes("gemini-2.5-pro"), false);
  assert.equal(mcpSrc.includes("gemini-3.8-flash"), true);
  sqlite.close();
});
