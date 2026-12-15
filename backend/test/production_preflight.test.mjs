import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { DatabaseSync } from 'node:sqlite';
import { mkdtempSync, existsSync, rmSync, readdirSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { assessPreflight, indexSql, schemaSql } from '../scripts/production-preflight.mjs';

const dir = new URL('../migrations/', import.meta.url);
const local = readdirSync(dir).filter(name => name.endsWith('.sql')).sort();
function fixture(count = 24) {
  const db = new DatabaseSync(':memory:');
  for (const name of local.slice(0, count)) db.exec(readFileSync(new URL(name, dir), 'utf8'));
  const input = {
    local,
    applied: local.slice(0, count),
    schema: db.prepare(schemaSql).all(),
    indexes: db.prepare(indexSql).all(),
    bookmark: '00000001-00000002-00000003-00000004',
  };
  return { db, input };
}

test('read-only preflight identifies exactly reviewed pending production migrations', () => {
  const { db, input } = fixture();
  try {
    const before = db.prepare('SELECT count(*) n FROM sqlite_master').get().n;
    assert.deepEqual(assessPreflight(input).pending, local.slice(24));
    assert.equal(db.prepare('SELECT count(*) n FROM sqlite_master').get().n, before);
    assert.deepEqual(Object.keys(input.schema[0]).sort(), ['column_name','column_type','default_value','primary_key','required','table_name']);
  } finally { db.close(); }
});

test('all real migrations satisfy post-migration identity/bio/presence/OAuth contracts', () => {
  const { db, input } = fixture(local.length);
  try { assert.deepEqual(assessPreflight({ ...input, postMigration: true }).pending, []); }
  finally { db.close(); }
});

test('pre-existing runtime-added bio stops duplicate ALTER before any migration', () => {
  const { db, input } = fixture();
  try {
    db.exec("ALTER TABLE users ADD COLUMN bio TEXT NOT NULL DEFAULT ''");
    assert.throws(() => assessPreflight({ ...input, schema: db.prepare(schemaSql).all() }), /migration 0025 drift/);
  } finally { db.close(); }
});

test('unknown or gapped remote migration history fails closed', () => {
  const { db, input } = fixture();
  try {
    assert.throws(() => assessPreflight({ ...input, applied: [...input.applied, '0030_unreviewed.sql'] }), /absent from this revision/);
    assert.throws(() => assessPreflight({ ...input, applied: input.applied.filter((_, i) => i !== 10) }), /contains a gap/);
    assert.throws(() => assessPreflight({ ...input, applied: [...input.applied, input.applied[0]] }), /duplicate/);
    assert.throws(() => assessPreflight({ ...input, applied: input.applied.slice(0, -1) }), /baseline migration history/);
  } finally { db.close(); }
});

test('missing recovery bookmark and unconfirmed post-migration inventory fail closed', () => {
  const { db, input } = fixture();
  try {
    for (const bookmark of [undefined, '', 'invalid bookmark']) assert.throws(() => assessPreflight({ ...input, bookmark }), /Time Travel bookmark/);
    assert.throws(() => assessPreflight({ ...input, postMigration: true }), /remain pending/);
  } finally { db.close(); }
});

test('missing users.disabled, legacy identity, and incompatible presence schema stop rollout', () => {
  const { db, input } = fixture();
  try {
    assert.throws(() => assessPreflight({ ...input, schema: input.schema.filter(r => r.column_name !== 'eve_id') }), /users.eve_id/);
    assert.throws(() => assessPreflight({ ...input, schema: input.schema.filter(r => !(r.table_name === 'users' && r.column_name === 'disabled')) }), /users.disabled/);
    db.exec('CREATE TABLE user_presence_sessions(user_id TEXT)');
    assert.throws(() => assessPreflight({ ...input, schema: db.prepare(schemaSql).all() }), /user_presence_sessions.session_id/);
  } finally { db.close(); }
});

test('post-migration rejects changed bio null/default semantics', () => {
  const { db, input } = fixture(local.length);
  try {
    const schema = input.schema.map(r => r.table_name === 'users' && r.column_name === 'bio' ? { ...r, required: 0 } : r);
    assert.throws(() => assessPreflight({ ...input, schema, postMigration: true }), /non-null empty-text contract/);
  } finally { db.close(); }
});

test('presence requires composite per-device ownership key, not just matching field names', () => {
  const { db, input } = fixture(local.length);
  try {
    const schema = input.schema.map(r => r.table_name === 'user_presence_sessions' && r.column_name === 'session_id' ? { ...r, primary_key: 0 } : r);
    assert.throws(() => assessPreflight({ ...input, schema }), /per-device lease constraint/);
  } finally { db.close(); }
});

test('migration 0053_mcp_oauth21.sql is recognized as pending before deployment and validated after migration', () => {
  const beforeIdx = local.indexOf('0053_mcp_oauth21.sql');
  assert.ok(beforeIdx > 0, '0053_mcp_oauth21.sql must exist in local migrations');

  // 1. Before migration 0053 is applied remotely, read-only preflight accepts missing OAuth tables and lists 0053 as pending
  const { db: preDb, input: preInput } = fixture(beforeIdx);
  try {
    const preReport = assessPreflight(preInput);
    assert.deepEqual(preReport.pending, ['0053_mcp_oauth21.sql']);
    // Drift: OAuth table created out-of-band before 0053 is recorded must fail preflight
    preDb.exec('CREATE TABLE mcp_oauth_clients (client_id TEXT PRIMARY KEY)');
    assert.throws(() => assessPreflight({ ...preInput, schema: preDb.prepare(schemaSql).all() }), /0053_mcp_oauth21\.sql/);
  } finally { preDb.close(); }

  // 2. Post-migration requires all three OAuth tables and exact columns/constraints
  const { db: postDb, input: postInput } = fixture(local.length);
  try {
    assert.deepEqual(assessPreflight({ ...postInput, postMigration: true }).pending, []);

    // Missing OAuth table after migration fails
    for (const table of ['mcp_oauth_clients', 'mcp_oauth_codes', 'mcp_oauth_tokens']) {
      const missingTableSchema = postInput.schema.filter(r => r.table_name !== table);
      assert.throws(() => assessPreflight({ ...postInput, schema: missingTableSchema, postMigration: true }), new RegExp(`Missing post-migration OAuth table ${table}`));
    }

    // Missing column fails
    const missingColSchema = postInput.schema.filter(r => !(r.table_name === 'mcp_oauth_tokens' && r.column_name === 'access_token_hash'));
    assert.throws(() => assessPreflight({ ...postInput, schema: missingColSchema, postMigration: true }), /mcp_oauth_tokens\.access_token_hash/);

    // Incorrect constraint / type / default fails
    const badTypeSchema = postInput.schema.map(r =>
      r.table_name === 'mcp_oauth_codes' && r.column_name === 'expires_at' ? { ...r, column_type: 'TEXT' } : r
    );
    assert.throws(() => assessPreflight({ ...postInput, schema: badTypeSchema, postMigration: true }), /Incompatible OAuth schema constraint on mcp_oauth_codes\.expires_at/);

    const badDefaultSchema = postInput.schema.map(r =>
      r.table_name === 'mcp_oauth_clients' && r.column_name === 'token_endpoint_auth_method' ? { ...r, default_value: null } : r
    );
    assert.throws(() => assessPreflight({ ...postInput, schema: badDefaultSchema, postMigration: true }), /Incompatible OAuth schema constraint on mcp_oauth_clients\.token_endpoint_auth_method/);
  } finally { postDb.close(); }
});

test('OAuth index preflight validates critical unique, family, and lookup indexes and rejects missing or altered indexes', () => {
  const { db, input } = fixture(local.length);
  try {
    // Missing index metadata must fail closed
    assert.throws(() => assessPreflight({ ...input, indexes: undefined, postMigration: true }), /index metadata is required/);

    // Removing UNIQUE constraint on access_token_hash or refresh_token_hash fails
    for (const col of ['access_token_hash', 'refresh_token_hash']) {
      const droppedUnique = input.indexes.filter(
        r => !(r.table_name === 'mcp_oauth_tokens' && r.column_name === col && Number(r.is_unique) === 1)
      );
      assert.throws(
        () => assessPreflight({ ...input, indexes: droppedUnique, postMigration: true }),
        new RegExp(`Missing or non-unique OAuth index on mcp_oauth_tokens\\(${col}\\)`)
      );

      const downgradedUnique = input.indexes.map(r =>
        r.table_name === 'mcp_oauth_tokens' && r.column_name === col && Number(r.is_unique) === 1
          ? { ...r, is_unique: 0 }
          : r
      );
      assert.throws(
        () => assessPreflight({ ...input, indexes: downgradedUnique, postMigration: true }),
        new RegExp(`Missing or non-unique OAuth index on mcp_oauth_tokens\\(${col}\\)`)
      );
    }

    // Removing or altering named family/lookup/expiry indexes fails
    const requiredNamed = [
      ['mcp_oauth_tokens', 'idx_mcp_oauth_tokens_family'],
      ['mcp_oauth_tokens', 'idx_mcp_oauth_tokens_user_email'],
      ['mcp_oauth_tokens', 'idx_mcp_oauth_tokens_access_hash'],
      ['mcp_oauth_tokens', 'idx_mcp_oauth_tokens_refresh_hash'],
      ['mcp_oauth_codes', 'idx_mcp_oauth_codes_client_id'],
      ['mcp_oauth_codes', 'idx_mcp_oauth_codes_expires_at'],
    ];
    for (const [table, idxName] of requiredNamed) {
      const missingIdx = input.indexes.filter(r => !(r.table_name === table && r.index_name === idxName));
      assert.throws(
        () => assessPreflight({ ...input, indexes: missingIdx, postMigration: true }),
        new RegExp(`Missing required OAuth index ${idxName}`)
      );

      const alteredCol = input.indexes.map(r =>
        r.table_name === table && r.index_name === idxName ? { ...r, column_name: 'created_at' } : r
      );
      assert.throws(
        () => assessPreflight({ ...input, indexes: alteredCol, postMigration: true }),
        new RegExp(`Incompatible OAuth index ${idxName}`)
      );
    }

    // Real SQLite DDL test: drop named index and verify preflight rejects
    db.exec('DROP INDEX idx_mcp_oauth_tokens_family');
    assert.throws(
      () => assessPreflight({ ...input, indexes: db.prepare(indexSql).all(), postMigration: true }),
      /Missing required OAuth index idx_mcp_oauth_tokens_family/
    );

    // Real SQLite DDL test: table built without UNIQUE on access_token_hash fails
    const badSqlDb = new DatabaseSync(':memory:');
    try {
      for (const name of local.slice(0, local.length - 1)) badSqlDb.exec(readFileSync(new URL(name, dir), 'utf8'));
      const orig0053 = readFileSync(new URL('0053_mcp_oauth21.sql', dir), 'utf8');
      badSqlDb.exec(orig0053.replace('access_token_hash TEXT NOT NULL UNIQUE,', 'access_token_hash TEXT NOT NULL,'));
      assert.throws(
        () => assessPreflight({
          local,
          applied: local,
          schema: badSqlDb.prepare(schemaSql).all(),
          indexes: badSqlDb.prepare(indexSql).all(),
          bookmark: input.bookmark,
          postMigration: true,
        }),
        /Missing or non-unique OAuth index on mcp_oauth_tokens\(access_token_hash\)/
      );
    } finally { badSqlDb.close(); }
  } finally { db.close(); }
});

test('deploy-worker.yml enforces main-only branch guard, read-only preflight separation, and production environment gate', () => {
  const workflow = readFileSync(new URL('../../.github/workflows/deploy-worker.yml', import.meta.url), 'utf8');
  assert.match(workflow, /^on:\s*\n\s*workflow_dispatch:/m);
  assert.doesNotMatch(workflow, /^\s*(push|pull_request):/m);
  assert.match(workflow, /permissions:\s*\n\s*contents:\s*read/);
  assert.match(workflow, /concurrency:\s*\n\s*group:\s*eve-production-worker\s*\n\s*cancel-in-progress:\s*false/);
  assert.match(workflow, /confirm_production:[\s\S]*?default:\s*false/);
  assert.match(workflow, /preflight_only:[\s\S]*?default:\s*true/);
  assert.match(workflow, /github\.ref != 'refs\/heads\/main'/);
  assert.match(workflow, /needs:\s*\[preflight\]/);
  assert.match(workflow, /environment:\s*production/);
  assert.match(workflow, /github\.ref == 'refs\/heads\/main' && inputs\.confirm_production == true && inputs\.preflight_only == false/);
  assert.match(workflow, /node scripts\/production-preflight\.mjs --post-migration/);
  assert.doesNotMatch(workflow, /echo "\$(?:GEMINI|DIAGNOSTIC|TELEGRAM|PREMIUM|OWNER|EVE_MCP)/);

  // 1. Default read-only preflight must NOT be blocked on main when confirm_production=false
  const preflightBlock = workflow.match(/^\s{2}preflight:\n([\s\S]*?)(?=^\s{2}deploy:)/m)?.[1] ?? '';
  assert.ok(preflightBlock.length > 0, 'preflight job block must exist');
  assert.doesNotMatch(preflightBlock, /^\s{4}if:\s*.*confirm_production/m, 'preflight job must allow read-only dispatch on main without confirm_production=true');

  // 2. Evaluate exact workflow conditions across dispatch scenarios
  const evalDeployGate = (ref, confirmProduction, preflightOnly) =>
    ref === 'refs/heads/main' && confirmProduction === true && preflightOnly === false;
  const evalNonMainGuardRejects = (ref) => ref !== 'refs/heads/main';

  assert.equal(evalNonMainGuardRejects('refs/heads/main'), false);
  assert.equal(evalDeployGate('refs/heads/main', false, true), false); // default read-only preflight on main never deploys
  assert.equal(evalNonMainGuardRejects('refs/heads/feature/test'), true);
  assert.equal(evalNonMainGuardRejects('refs/tags/v1.0.0'), true);
  assert.equal(evalDeployGate('refs/heads/feature/test', true, false), false); // non-main never deploys
  assert.equal(evalDeployGate('refs/heads/main', true, true), false); // confirmed preflight-only never deploys
  assert.equal(evalDeployGate('refs/heads/main', false, false), false); // unconfirmed never deploys
  assert.equal(evalDeployGate('refs/heads/main', true, false), true); // all 3 required conditions

  // 3. github.ref must NEVER be interpolated directly into any shell `run:` script
  const runBlocks = [...workflow.matchAll(/run:\s*\|\n((?:[ \t]+.*\n?)*)/g)].map(m => m[1]);
  assert.ok(runBlocks.length > 0);
  for (const script of runBlocks) {
    assert.doesNotMatch(script, /\$\{\{\s*github\.ref\s*\}\}/, 'github.ref must not be directly interpolated in run scripts');
  }

  // 4. Execute the branch-guard step script with hostile ref strings to prove no shell command injection
  const guardMatch = workflow.match(
    /- name: Enforce refs\/heads\/main branch guard[\s\S]*?DISPATCH_REF:\s*\$\{\{\s*github\.ref\s*\}\}\s*\n\s*run:\s*\|\n((?:\s{10}.*\n?)*)/
  );
  assert.ok(guardMatch, 'branch guard step must pass github.ref via DISPATCH_REF env var');
  const guardScript = guardMatch[1].replace(/^ {10}/gm, '');
  const scratch = mkdtempSync(join(tmpdir(), 'deploy-guard-test-'));
  try {
    const marker = join(scratch, 'injected');
    for (const hostileRef of [
      `refs/heads/$(touch ${marker})`,
      `refs/heads/'; touch ${marker}; '`,
      `refs/heads/\`touch ${marker}\``,
    ]) {
      const res = spawnSync('bash', ['-euo', 'pipefail', '-c', guardScript], {
        env: { PATH: process.env.PATH, DISPATCH_REF: hostileRef },
        encoding: 'utf8',
      });
      assert.equal(res.status, 1);
      assert.match(res.stdout, /::error::/);
      assert.equal(existsSync(marker), false, `shell injection executed for ref: ${hostileRef}`);
    }
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});
