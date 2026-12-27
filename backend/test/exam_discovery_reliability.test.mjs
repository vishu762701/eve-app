import test from "node:test";
import assert from "node:assert/strict";
import { isolatedD1 } from "./support/sqliteD1.mjs";
import {
  classifyRetryableOutcome,
  expandExamSearchTokens,
  InFlightCoalescer,
  LOOKUP_OPERATION_BUDGET_MS,
  matchOfficialRegistryHints,
  MIN_GEMINI_ATTEMPT_BUDGET_MS,
  normalizeExamSearchQuery,
  OperationDeadline,
  STAGE_OPERATION_BUDGET_MS,
  SUGGEST_OPERATION_BUDGET_MS,
} from "../src/services/examDiscoveryBudget.ts";
import {
  executeGeminiWithFailover,
  runAdminExamSuggest,
} from "../src/services/adminAiCopilot.ts";
import { OFFICIAL_BOARD_ADAPTERS } from "../src/services/officialBoardAdapters.ts";
import { runOfficialDocGate } from "../src/services/officialDocGate.ts";

const ownerUser = {
  id: "owner-1",
  uid: "owner-1",
  email: "owner@eve.test",
  role: "owner",
  isAdmin: true,
  isOwner: true,
  rights: ["manage_exams", "manage_syllabus"],
};

test("Phase 3 Budget & Normalization: OperationDeadline never resets 0ms to full timeout, Devanagari/Hindi/aliases normalize cleanly", () => {
  // Deterministic clock
  let now = 1_000;
  const dl = new OperationDeadline(5_000, () => now);
  assert.equal(dl.remainingMs(), 5_000);
  assert.equal(dl.cappedTimeout(10_000, 350), 5_000);
  assert.equal(dl.cappedTimeout(2_000, 350), 2_000);
  assert.equal(dl.canRetry(1_200), true);

  now = 5_800; // 200ms left (< 350ms min)
  assert.equal(dl.remainingMs(), 200);
  assert.equal(dl.cappedTimeout(10_000, 350), 0, "Insufficient remaining budget must return 0, never reset");
  assert.equal(dl.canRetry(1_200), false);

  now = 9_999; // Expired completely
  assert.equal(dl.remainingMs(), 0);
  assert.equal(dl.isExhausted(), true);
  assert.equal(dl.cappedTimeout(10_000, 350), 0, "Expired 0ms budget must NEVER reset to 10s");

  // Cancellation stops work immediately
  now = 1_000;
  const dl2 = new OperationDeadline(5_000, () => now);
  dl2.cancel();
  assert.equal(dl2.isCancelled(), true);
  assert.equal(dl2.cappedTimeout(5_000, 350), 0);

  // Server operation budgets sit strictly inside Android client read timeouts (20s / 45s / 35s)
  assert.ok(SUGGEST_OPERATION_BUDGET_MS < 20_000);
  assert.ok(LOOKUP_OPERATION_BUDGET_MS < 45_000);
  assert.ok(STAGE_OPERATION_BUDGET_MS < 35_000);

  // Normalization across English, Hindi, Devanagari digits, Roman numerals, spacing
  assert.equal(normalizeExamSearchQuery(""), "");
  assert.equal(normalizeExamSearchQuery("   RPSC   Paper   II  "), "rpsc paper 2");
  assert.equal(normalizeExamSearchQuery("पेपर २ इतिहास"), "पेपर 2 इतिहास");
  assert.ok(expandExamSearchTokens("First Grade").includes("rpsc school lecturer"));
  assert.ok(expandExamSearchTokens("1st Grade").includes("school lecturer"));
  assert.ok(expandExamSearchTokens("प्रथम श्रेणी").includes("school lecturer"));
  assert.ok(expandExamSearchTokens("SSC CGL").includes("combined graduate level"));
  assert.ok(expandExamSearchTokens("रीट").includes("rbse reet"));

  // Registry alias matching without fabricating verification
  const fgHints = matchOfficialRegistryHints("RPSC First Grade");
  assert.ok(fgHints.some((h) => /School Lecturer/i.test(h.officialName) && h.conductingBoard === "RPSC"));
  const rajPolHints = matchOfficialRegistryHints("Rajasthan Police");
  assert.ok(rajPolHints.some((h) => /Rajasthan Police/i.test(h.officialName) && h.isBundle === true));

  // Retryable outcome classification never leaks raw exceptions/secrets
  assert.equal(classifyRetryableOutcome({ status: 429 }).category, "rate_limit");
  assert.equal(classifyRetryableOutcome({ status: 429 }).retryable, true);
  assert.equal(classifyRetryableOutcome({ status: 401 }).category, "auth_expired");
  assert.equal(classifyRetryableOutcome({ status: 401 }).retryable, false);
  assert.equal(classifyRetryableOutcome({ code: "BUDGET_EXHAUSTED" }).retryable, true);
});

test("Phase 3 Coalescer: duplicate concurrent normalized requests coalesce to a single upstream call", async () => {
  const coalescer = new InFlightCoalescer();
  let calls = 0;
  let release;
  const gate = new Promise((r) => { release = r; });
  const work = async () => {
    calls++;
    await gate;
    return { ok: true, calls };
  };
  const a = coalescer.run("rpsc-1st", work);
  const b = coalescer.run("rpsc-1st", work);
  assert.equal(a.coalesced, false);
  assert.equal(b.coalesced, true);
  assert.equal(coalescer.size(), 1);
  release();
  const [ra, rb] = await Promise.all([a.promise, b.promise]);
  assert.equal(calls, 1);
  assert.deepEqual(ra, rb);
  assert.equal(coalescer.size(), 0);
});

test("Phase 3 Search Independence (R3/R4): autocomplete stays useful when Gemini is missing, rate-limited, times out, or returns malformed JSON", async () => {
  const { d1, sqlite } = isolatedD1();
  try {
    const now = Date.now();
    // Seed one real verified Vault syllabus for RPSC School Lecturer
    sqlite
      .prepare(
        `INSERT INTO official_documents (
           id, sha256, board_name, exam_key, exam_name, official_year,
           source_url, source_host, capture_method, verification_status,
           syllabus_page_range, file_name, file_size_bytes, vault_file_id, vault_message_id, storage_ref,
           doc_type, verify_json, verifier_version, approved_at, revoked_at, revoke_reason,
           is_latest, superseded_at, superseded_by_doc_id, edition_label, department, subject, paper,
           created_at, updated_at
         ) VALUES ('v-rpsc-1', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'RPSC', 'rpsc school lecturer', 'RPSC School Lecturer Paper I', 2026,
           'https://rpsc.rajasthan.gov.in/syl.pdf', 'rpsc.rajasthan.gov.in', 'worker_fetch', 'verified_official',
           '1-4', 'syl.pdf', 1024, 'vf1', 1, 'tg:v1', 'syllabus', '{}', 'v1', ?, NULL, '', 1, NULL, '', '2026', 'Edu', '', '1', ?, ?)`
      )
      .run(now, now, now);

    // 1. No Gemini key configured -> preserves strict 503 AI_NOT_CONFIGURED while attaching deterministic fallbackSuggestions!
    await assert.rejects(
      () => runAdminExamSuggest(d1, { DB: d1 }, ownerUser, { query: "RPSC First Grade" }),
      (err) =>
        err?.status === 503 &&
        err?.code === "AI_NOT_CONFIGURED" &&
        Array.isArray(err?.extra?.fallbackSuggestions) &&
        err.extra.fallbackSuggestions.some((s) => /School Lecturer/i.test(s.officialName)) &&
        err.extra.fallbackSuggestions.every((s) => s.shortMeta === "Verified Vault Syllabus" || s.verificationStatus === "unverified")
    );

    // 2. Gemini returns HTTP 429 rate limit -> preserves strict 429 quota signal AND attaches fallbackSuggestions!
    const envWithKey = { DB: d1, GEMINI_API_KEY_1: "synthetic-test-key" };
    await assert.rejects(
      () =>
        runAdminExamSuggest(d1, envWithKey, ownerUser, { query: "SSC CGL" }, {
          fetchImpl: async () => new Response("quota exceeded", { status: 429 }),
          now: () => now + 1000,
        }),
      (err) =>
        err?.status === 429 &&
        Array.isArray(err?.extra?.fallbackSuggestions) &&
        err.extra.fallbackSuggestions.some((s) => /SSC CGL/i.test(s.officialName)) &&
        err.extra.retryable === true
    );

    // 3. Gemini returns malformed JSON -> still returns useful candidates!
    const malRes = await runAdminExamSuggest(d1, { DB: d1, GEMINI_API_KEY_2: "synthetic-key-2" }, ownerUser, { query: "UPSC Civil Services" }, {
      fetchImpl: async () => new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: "{bad json" }] } }] }), { status: 200 }),
      now: () => now + 2000,
    });
    assert.ok(malRes.suggestions.some((s) => /UPSC Civil Services/i.test(s.officialName)));
    assert.equal(malRes.aiEnrichmentStatus, "invalid_output");
    assert.equal(malRes.retryable, true);

    // 4. Gemini timeout (AbortError) -> returns useful candidates with honest timeout status!
    const toRes = await runAdminExamSuggest(d1, { DB: d1, GEMINI_API_KEY_3: "synthetic-key-3" }, ownerUser, { query: "RRB NTPC" }, {
      fetchImpl: async () => {
        const e = new Error("aborted");
        e.name = "AbortError";
        throw e;
      },
      now: () => now + 3000,
    });
    assert.ok(toRes.suggestions.some((s) => /RRB NTPC/i.test(s.officialName)));
    assert.equal(toRes.aiEnrichmentStatus, "timeout");
    assert.equal(toRes.retryable, true);

    // 5. Vault hit surfaces verified_official directly on matching query (even with Gemini unconfigured)!
    await assert.rejects(
      () => runAdminExamSuggest(d1, { DB: d1 }, ownerUser, { query: "RPSC School Lecturer" }),
      (err) => {
        const vaultMatch = err?.extra?.fallbackSuggestions?.find((s) => s.officialName === "RPSC School Lecturer Paper I");
        return err?.status === 503 && vaultMatch && vaultMatch.verificationStatus === "verified_official";
      }
    );
  } finally {
    sqlite.close();
  }
});

test("Phase 3 Deadlines & All 11 Board Adapters (R5/R9): expired deadline fires 0 Gemini/Files API calls; all 11 boards have strict official hosts", async () => {
  // executeGeminiWithFailover refuses to start when deadline has < MIN_GEMINI_ATTEMPT_BUDGET_MS
  let fetchCalls = 0;
  const expiredDl = new OperationDeadline(MIN_GEMINI_ATTEMPT_BUDGET_MS - 100, () => 1_000);
  await assert.rejects(
    () =>
      executeGeminiWithFailover({
        env: { DB: /** @type {any} */ ({}), GEMINI_API_KEY_1: "synth" },
        fetchImpl: async () => {
          fetchCalls++;
          return new Response("{}", { status: 200 });
        },
        nowMs: 1_000,
        deadline: expiredDl,
        payload: { contents: [] },
      }),
    (err) => err?.code === "AI_TIMEOUT"
  );
  assert.equal(fetchCalls, 0);

  // runOfficialDocGate skips Files API upload completely when remaining timeout budget expired
  let gateFetches = 0;
  const gateRes = await runOfficialDocGate({
    env: { DB: /** @type {any} */ ({}), GEMINI_API_KEY_1: "synth" },
    pdfBytes: new Uint8Array(Buffer.from("%PDF-1.4\n%%EOF\n")),
    sourceUrl: "https://rpsc.rajasthan.gov.in/syllabus.pdf",
    fileName: "syllabus.pdf",
    timeoutMs: 100,
    fetchImpl: async () => {
      gateFetches++;
      return new Response("{}", { status: 200 });
    },
  });
  assert.equal(gateRes.decision, "REJECT");
  assert.equal(gateRes.errorCode, "BUDGET_EXHAUSTED");
  assert.equal(gateFetches, 0);

  // Audit all 11 official board adapters
  const expectedBoards = [
    "rpsc",
    "rssb",
    "raj_police",
    "rbse_reet",
    "upsc",
    "ssc",
    "nmc",
    "nta",
    "rrb",
    "ibps",
    "sbi",
  ];
  assert.equal(OFFICIAL_BOARD_ADAPTERS.length, 11);
  for (const id of expectedBoards) {
    const ad = OFFICIAL_BOARD_ADAPTERS.find((b) => b.id === id);
    assert.ok(ad, `Missing expected board adapter: ${id}`);
    assert.ok(ad.officialHosts.length >= 1, `Adapter ${id} must declare official hosts`);
    for (const h of ad.officialHosts) {
      assert.match(h, /\.(gov\.in|nic\.in|ac\.in|org\.in|in)$/, `Suspicious non-official host ${h} on ${id}`);
    }
  }
});
