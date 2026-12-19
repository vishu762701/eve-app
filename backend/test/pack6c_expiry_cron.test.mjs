import test from "node:test";
import assert from "node:assert/strict";
import worker from "../src/index.ts";
import { runPremiumExpiryReminders } from "../src/services/premiumExpiryCron.ts";
import { isolatedD1 } from "./support/sqliteD1.mjs";

const HOUR_MS = 3_600_000;
const DAY_MS = 86_400_000;

test("Pack 6C: 3-stage expiry reminder cron detects 7D, 1D, EXPIRED and strictly deduplicates", async (t) => {
  const { sqlite, d1 } = isolatedD1();
  t.after(() => sqlite.close());

  const now = 1_766_100_000_000;
  const insertUser = sqlite.prepare(
    `INSERT INTO users (id, email, display_name, created_at, last_active) VALUES (?, ?, ?, ?, ?)`
  );
  for (const uid of ["stu_7d", "stu_1d", "stu_exp", "stu_life", "stu_rev", "stu_ref", "stu_far", "stu_old"]) {
    insertUser.run(uid, `${uid}@example.com`, uid, now - 60 * DAY_MS, now);
  }
  const insertGrant = sqlite.prepare(
    `INSERT INTO premium_entitlement_grants (
       id, user_id, plan_id, plan_name, scope_type, scope_exam_id,
       starts_at, expires_at, is_lifetime, status, source, order_id, purchase_token_hash, created_at, updated_at
     ) VALUES (?, ?, 'default', ?, ?, ?, ?, ?, ?, ?, 'PLAY_BILLING', ?, '', ?, ?)`
  );

  // 7D candidate: 6.5 days remaining
  insertGrant.run("gr_7d", "stu_7d", "RAS Pass", "EXAM", "exam_ras", now - 20 * DAY_MS, now + 6.5 * DAY_MS, 0, "ACTIVE", "ORD_7D", now, now);
  // 1D candidate: 12h remaining
  insertGrant.run("gr_1d", "stu_1d", "Premium Pro", "GLOBAL", "", now - 29 * DAY_MS, now + 12 * HOUR_MS, 0, "ACTIVE", "ORD_1D", now, now);
  // EXPIRED candidate: expired 10h ago
  insertGrant.run("gr_exp", "stu_exp", "Premium Pro", "GLOBAL", "", now - 31 * DAY_MS, now - 10 * HOUR_MS, 0, "ACTIVE", "ORD_EXP", now, now);
  // Must NOT trigger: lifetime, revoked, refunded, too far (15d), too old (72h ago)
  insertGrant.run("gr_life", "stu_life", "Lifetime", "GLOBAL", "", now - 10 * DAY_MS, null, 1, "ACTIVE", "ORD_LIFE", now, now);
  insertGrant.run("gr_rev", "stu_rev", "Revoked", "GLOBAL", "", now - 10 * DAY_MS, now + 12 * HOUR_MS, 0, "REVOKED", "ORD_REV", now, now);
  insertGrant.run("gr_ref", "stu_ref", "Refunded", "GLOBAL", "", now - 10 * DAY_MS, now - 5 * HOUR_MS, 0, "REFUNDED", "ORD_REF", now, now);
  insertGrant.run("gr_far", "stu_far", "Far", "GLOBAL", "", now - 5 * DAY_MS, now + 15 * DAY_MS, 0, "ACTIVE", "ORD_FAR", now, now);
  insertGrant.run("gr_old", "stu_old", "Old", "GLOBAL", "", now - 40 * DAY_MS, now - 72 * HOUR_MS, 0, "EXPIRED", "ORD_OLD", now, now);

  const env = { DB: d1 };

  // First run: strictly 1 each for 7D, 1D, EXPIRED
  const run1 = await runPremiumExpiryReminders(env, now);
  assert.equal(run1.sent7d, 1);
  assert.equal(run1.sent1d, 1);
  assert.equal(run1.sentExpired, 1);
  assert.equal(run1.skippedDuplicate, 0);

  const notifRows1 = sqlite.prepare("SELECT user_id, type FROM student_notifications ORDER BY user_id ASC").all();
  assert.equal(notifRows1.length, 3);
  assert.deepEqual(
    notifRows1.map((r) => `${r.user_id}:${r.type}`).sort(),
    ["stu_1d:premium_expiry_1d", "stu_7d:premium_expiry_7d", "stu_exp:premium_expired"]
  );

  // Second run at same window: ZERO duplicate inserts or notifications
  const run2 = await runPremiumExpiryReminders(env, now + HOUR_MS);
  assert.equal(run2.sent7d, 0);
  assert.equal(run2.sent1d, 0);
  assert.equal(run2.sentExpired, 0);
  assert.equal(run2.skippedDuplicate, 3);

  const totalNotifs = sqlite.prepare("SELECT COUNT(*) AS cnt FROM student_notifications").get().cnt;
  assert.equal(totalNotifs, 3);

  // Verify Worker scheduled() export calls ctx.waitUntil cleanly
  const resolvedWorker = typeof worker?.scheduled === "function" ? worker : worker?.default;
  assert.equal(typeof resolvedWorker?.scheduled, "function");
  const waitPromises = [];
  resolvedWorker.scheduled(
    { scheduledTime: now + HOUR_MS },
    env,
    { waitUntil: (p) => waitPromises.push(p) }
  );
  assert.equal(waitPromises.length, 1);
  await Promise.all(waitPromises);
  const totalNotifsAfterScheduled = sqlite.prepare("SELECT COUNT(*) AS cnt FROM student_notifications").get().cnt;
  assert.equal(totalNotifsAfterScheduled, 3);
});
