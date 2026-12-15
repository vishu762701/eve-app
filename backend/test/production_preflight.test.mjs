import test from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { readdirSync, readFileSync } from 'node:fs';
import { assessPreflight, schemaSql } from '../scripts/production-preflight.mjs';

const dir = new URL('../migrations/', import.meta.url);
const local = readdirSync(dir).filter(name => name.endsWith('.sql')).sort();
function fixture(count = 24) {
  const db = new DatabaseSync(':memory:');
  for (const name of local.slice(0, count)) db.exec(readFileSync(new URL(name, dir), 'utf8'));
  const input = { local, applied: local.slice(0, count), schema: db.prepare(schemaSql).all(), bookmark: '00000001-00000002-00000003-00000004' };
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

test('deploy-worker.yml enforces main-only branch guard, read-only preflight separation, and production environment gate', () => {
  const workflow = readFileSync(new URL('../../.github/workflows/deploy-worker.yml', import.meta.url), 'utf8');
  assert.match(workflow, /^on:\s*\n\s*workflow_dispatch:/m);
  assert.doesNotMatch(workflow, /^\s*(push|pull_request):/m);
  assert.match(workflow, /permissions:\s*\n\s*contents:\s*read/);
  assert.match(workflow, /github\.ref != 'refs\/heads\/main'/);
  assert.match(workflow, /needs:\s*\[preflight\]/);
  assert.match(workflow, /environment:\s*production/);
  assert.match(workflow, /github\.ref == 'refs\/heads\/main' && inputs\.confirm_production == true && inputs\.preflight_only == false/);
  assert.match(workflow, /node scripts\/production-preflight\.mjs --post-migration/);
  assert.doesNotMatch(workflow, /echo "\$(?:GEMINI|DIAGNOSTIC|TELEGRAM|PREMIUM|OWNER|EVE_MCP)/);
});
