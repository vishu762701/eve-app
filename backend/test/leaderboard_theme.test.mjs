import test from "node:test";
import assert from "node:assert/strict";
import { Hono } from "hono";
import { adminRoutes } from "../src/routes/admin.ts";
import { authRoutes } from "../src/routes/auth.ts";
import { examRoutes } from "../src/routes/exams.ts";
import { leaderboardRoutes } from "../src/routes/leaderboard.ts";
import { readAppConfig, toPublicAppConfig } from "../src/util/appConfig.ts";
import { getReadDb } from "../src/util/d1Session.ts";
import { matchStudentEdgeCache, storeStudentEdgeCache } from "../src/util/edgeCache.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const OWNER_EMAIL = "owner@eve.test";

function installMockCaches() {
  const store = new Map();
  const prev = globalThis.caches;
  globalThis.caches = {
    default: {
      async match(request) {
        const key = typeof request === "string" ? request : request.url;
        const cached = store.get(key);
        return cached ? cached.clone() : undefined;
      },
      async put(request, response) {
        const key = typeof request === "string" ? request : request.url;
        store.set(key, response.clone());
      },
      async delete(request) {
        const key = typeof request === "string" ? request : request.url;
        return store.delete(key);
      },
    },
  };
  return {
    store,
    restore() {
      globalThis.caches = prev;
    },
  };
}

test("leaderboard theme supports global default, per-exam override, applyToAllExams, resetToGlobal, and Edge Cache purge", async () => {
  const mockCache = installMockCaches();
  try {
    await isolatedD1(async ({ db }) => {
      await db
        .prepare("INSERT INTO admins (email, role, custom_title, added_by, added_at) VALUES (?, 'owner', 'Owner', ?, ?)")
        .bind(OWNER_EMAIL, OWNER_EMAIL, Date.now())
        .run();

      await db
        .prepare(
          "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, leaderboard_theme) VALUES (?, ?, ?, ?, ?, ?)"
        )
        .bind("exam-1", "UPSC Prelims", 60, "GS", 50, "")
        .run();

      const activeUser = { uid: "owner-1", email: OWNER_EMAIL, isAdmin: true };
      const app = new Hono();
      app.use("*", async (c, next) => {
        c.set("user", activeUser);
        await next();
      });
      app.get("/api/app-config", async (c) => {
        const cached = await matchStudentEdgeCache(c);
        if (cached) return cached;
        const cfg = await readAppConfig(getReadDb(c.env.DB));
        return storeStudentEdgeCache(c, c.json({ success: true, data: toPublicAppConfig(cfg) }));
      });
      app.route("/api/admin", adminRoutes);
      app.route("/api/exams", examRoutes);
      app.route("/api/leaderboard", leaderboardRoutes);

      const env = { DB: db, OWNER_EMAILS: OWNER_EMAIL };
      const req = (path, init = {}) => app.fetch(new Request("https://example.test" + path, init), env, {});

      // 1. Set global theme via PUT /api/admin/app-config
      const globalTheme = {
        heroIcon: "tg_anim:1001",
        rank1Icon: "[tg_emoji:2001:🥇]",
        rank2Icon: "[tg_emoji:2002:🥈]",
        rank3Icon: "[tg_emoji:2003:🥉]",
      };
      const putGlobal = await req("/api/admin/app-config", {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ leaderboardTheme: globalTheme }),
      });
      assert.equal(putGlobal.status, 200);

      // Student reads overall & exam-1 leaderboard -> inherits global theme and warms Edge Cache
      activeUser.uid = "student-1";
      activeUser.email = "student1@eve.test";
      activeUser.isAdmin = false;

      const pubCfgRes = await req("/api/app-config");
      assert.equal(pubCfgRes.status, 200);
      assert.deepEqual((await pubCfgRes.json()).data.leaderboardTheme, globalTheme);

      const lbOverallMiss = await req("/api/leaderboard?examId=overall");
      assert.equal(lbOverallMiss.status, 200);
      assert.equal(lbOverallMiss.headers.get("X-Eve-Edge-Cache"), "MISS");
      assert.deepEqual((await lbOverallMiss.json()).theme, globalTheme);

      const lbOverallHit = await req("/api/leaderboard?examId=overall");
      assert.equal(lbOverallHit.headers.get("X-Eve-Edge-Cache"), "HIT");

      const lbExamInherit = await req("/api/leaderboard?examId=exam-1");
      assert.equal(lbExamInherit.status, 200);
      assert.deepEqual((await lbExamInherit.json()).theme, globalTheme);

      // 2. Admin sets per-exam override on exam-1 -> purges Edge Cache
      activeUser.uid = "owner-1";
      activeUser.email = OWNER_EMAIL;
      activeUser.isAdmin = true;

      const examOverride = {
        heroIcon: "tg_anim_st:9001",
        rank1Icon: "[tg_emoji:3001:👑]",
        rank2Icon: "[tg_emoji:3002:🥈]",
        rank3Icon: "[tg_emoji:3003:🥉]",
      };
      const putExamTheme = await req("/api/exams/exam-1/leaderboard-theme", {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ leaderboardTheme: examOverride }),
      });
      assert.equal(putExamTheme.status, 200);
      assert.equal((await putExamTheme.json()).data.isOverride, true);

      // Student reads exam-1 AND composite attemptKey leaderboard -> receives override and MISS after purge
      activeUser.uid = "student-1";
      activeUser.email = "student1@eve.test";
      activeUser.isAdmin = false;

      const lbExamOverride = await req("/api/leaderboard?examId=exam-1");
      assert.equal(lbExamOverride.headers.get("X-Eve-Edge-Cache"), "MISS");
      assert.deepEqual((await lbExamOverride.json()).theme, examOverride);

      const lbAttemptOverride = await req("/api/leaderboard?examId=exam-1__gen-99");
      assert.equal(lbAttemptOverride.status, 200);
      assert.deepEqual((await lbAttemptOverride.json()).theme, examOverride);

      const examsListRes = await req("/api/exams");
      assert.equal(examsListRes.status, 200);
      const examEntry = (await examsListRes.json()).data.find((e) => e.id === "exam-1");
      assert.deepEqual(examEntry.leaderboardTheme, examOverride);

      // 3. Admin applies global theme to all exams via POST /api/admin/leaderboard-theme
      activeUser.uid = "owner-1";
      activeUser.email = OWNER_EMAIL;
      activeUser.isAdmin = true;

      const updatedGlobal = {
        heroIcon: "tg_anim:7777",
        rank1Icon: "[tg_emoji:8001:🥇]",
        rank2Icon: "",
        rank3Icon: "",
      };
      const applyAllRes = await req("/api/admin/leaderboard-theme", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ leaderboardTheme: updatedGlobal, applyToAllExams: true }),
      });
      assert.equal(applyAllRes.status, 200);
      assert.equal((await applyAllRes.json()).data.applyToAllExams, true);

      // Edge cache should be purged; exam-1 now resolves updatedGlobal
      activeUser.uid = "student-1";
      activeUser.email = "student1@eve.test";
      activeUser.isAdmin = false;

      const lbAfterApplyAll = await req("/api/leaderboard?examId=exam-1");
      assert.equal(lbAfterApplyAll.headers.get("X-Eve-Edge-Cache"), "MISS");
      assert.deepEqual((await lbAfterApplyAll.json()).theme, updatedGlobal);

      // 4. Set override again and test resetToGlobal: true
      activeUser.uid = "owner-1";
      activeUser.email = OWNER_EMAIL;
      activeUser.isAdmin = true;

      await req("/api/exams/exam-1/leaderboard-theme", {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ leaderboardTheme: examOverride }),
      });
      const resetRes = await req("/api/exams/exam-1/leaderboard-theme", {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ resetToGlobal: true }),
      });
      assert.equal(resetRes.status, 200);
      assert.equal((await resetRes.json()).data.isOverride, false);

      activeUser.uid = "student-1";
      activeUser.email = "student1@eve.test";
      activeUser.isAdmin = false;

      const lbAfterReset = await req("/api/leaderboard?examId=exam-1");
      assert.deepEqual((await lbAfterReset.json()).theme, updatedGlobal);

      // 5. Multi-select examIds rollout + bankQuestionCount + /api/auth/me isOwner
      await db
        .prepare(
          "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, leaderboard_theme) VALUES (?, ?, ?, ?, ?, ?)"
        )
        .bind("exam-2", "SSC CGL", 60, "SSC", 25, "")
        .run();
      await db
        .prepare(
          "INSERT INTO exams (id, exam_name, time_limit_minutes, category, question_count, leaderboard_theme) VALUES (?, ?, ?, ?, ?, ?)"
        )
        .bind("exam-3", "RRB NTPC", 60, "Railways", 25, "")
        .run();
      await db
        .prepare(
          "INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        )
        .bind("q-1", "exam-1", "2+2?", "3", "4", "5", "6", "B")
        .run();
      await db
        .prepare(
          "INSERT INTO questions (id, exam_id, question_text, option_a, option_b, option_c, option_d, correct_answer) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        )
        .bind("q-2", "exam-1", "3+3?", "5", "6", "7", "8", "B")
        .run();

      activeUser.uid = "owner-1";
      activeUser.email = OWNER_EMAIL;
      activeUser.isAdmin = true;

      app.route("/api/auth", authRoutes);
      const authMeRes = await req("/api/auth/me");
      assert.equal(authMeRes.status, 200);
      assert.equal((await authMeRes.json()).data.isOwner, true);

      const selectedTheme = {
        heroIcon: "tg_anim_st:101:202:303:112233,445566",
        rank1Icon: "[tg_emoji:4001:🥇]",
        rank2Icon: "",
        rank3Icon: "",
      };
      const applySelectedRes = await req("/api/admin/leaderboard-theme", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          leaderboardTheme: selectedTheme,
          examIds: ["exam-1", "exam-2"],
          updateGlobal: false,
        }),
      });
      assert.equal(applySelectedRes.status, 200);
      assert.deepEqual((await applySelectedRes.json()).data.examIds, ["exam-1", "exam-2"]);

      const examsAfterSelected = (await (await req("/api/exams")).json()).data;
      const e1 = examsAfterSelected.find((e) => e.id === "exam-1");
      const e2 = examsAfterSelected.find((e) => e.id === "exam-2");
      const e3 = examsAfterSelected.find((e) => e.id === "exam-3");
      assert.equal(e1.bankQuestionCount, 2);
      assert.equal(e2.bankQuestionCount, 0);
      assert.deepEqual(e1.leaderboardTheme, selectedTheme);
      assert.deepEqual(e2.leaderboardTheme, selectedTheme);
      assert.deepEqual(e3.leaderboardTheme, { heroIcon: "", rank1Icon: "", rank2Icon: "", rank3Icon: "" });

      // Put exam theme targeting multiple selected exams via /api/exams/:id/leaderboard-theme
      const putMulti = await req("/api/exams/exam-2/leaderboard-theme", {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ leaderboardTheme: examOverride, examIds: ["exam-2", "exam-3"] }),
      });
      assert.equal(putMulti.status, 200);
      assert.equal((await putMulti.json()).data.appliedCount, 2);
      const lbE3 = await req("/api/leaderboard?examId=exam-3");
      assert.deepEqual((await lbE3.json()).theme, examOverride);
    });
  } finally {
    mockCache.restore();
  }
});
