import { execFileSync } from 'node:child_process';
import { readdirSync, appendFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';

// Schema metadata only: never export users, tokens, answers or account records.
export const schemaSql = `SELECT m.name AS table_name, p.name AS column_name,
  p.type AS column_type, p."notnull" AS required, p.dflt_value AS default_value, p.pk AS primary_key
  FROM sqlite_master m JOIN pragma_table_info(m.name) p
  WHERE m.type = 'table' AND m.name IN
  ('users','admins','admin_rights','app_content','admin_audit_log',
   'user_presence_sessions','emoji_packs','emoji_items','feedback_admin_replies',
   'mcp_oauth_clients','mcp_oauth_codes','mcp_oauth_tokens')`;

export const indexSql = `SELECT m.name AS table_name, il.name AS index_name,
  il."unique" AS is_unique, il.origin AS origin, ii.seqno AS seqno, ii.name AS column_name
  FROM sqlite_master m
  JOIN pragma_index_list(m.name) il
  JOIN pragma_index_info(il.name) ii
  WHERE m.type = 'table' AND m.name IN
  ('mcp_oauth_clients','mcp_oauth_codes','mcp_oauth_tokens')
  ORDER BY m.name, il.name, ii.seqno`;

const requiredColumns = {
  users: ['id', 'email', 'eve_id', 'username', 'phone', 'dob', 'category', 'disabled'],
  admins: ['email'], admin_rights: ['email'], app_content: ['id', 'body'],
  admin_audit_log: ['id'], emoji_packs: ['id'], emoji_items: ['id', 'pack_id'],
};

const oauthSchema = {
  mcp_oauth_clients: [
    ['client_id', 'TEXT', 0, 1, null],
    ['client_name', 'TEXT', 1, 0, null],
    ['client_secret_hash', 'TEXT', 0, 0, null],
    ['redirect_uris_json', 'TEXT', 1, 0, null],
    ['grant_types_json', 'TEXT', 1, 0, null],
    ['response_types_json', 'TEXT', 1, 0, null],
    ['token_endpoint_auth_method', 'TEXT', 1, 0, "'none'"],
    ['scope', 'TEXT', 1, 0, null],
    ['created_at', 'INTEGER', 1, 0, null],
    ['revoked_at', 'INTEGER', 0, 0, null],
  ],
  mcp_oauth_codes: [
    ['code_hash', 'TEXT', 0, 1, null],
    ['client_id', 'TEXT', 1, 0, null],
    ['user_uid', 'TEXT', 1, 0, null],
    ['user_email', 'TEXT', 1, 0, null],
    ['redirect_uri', 'TEXT', 1, 0, null],
    ['scope', 'TEXT', 1, 0, null],
    ['resource', 'TEXT', 1, 0, null],
    ['code_challenge', 'TEXT', 1, 0, null],
    ['code_challenge_method', 'TEXT', 1, 0, null],
    ['expires_at', 'INTEGER', 1, 0, null],
    ['used_at', 'INTEGER', 0, 0, null],
    ['created_at', 'INTEGER', 1, 0, null],
  ],
  mcp_oauth_tokens: [
    ['id', 'TEXT', 0, 1, null],
    ['token_family_id', 'TEXT', 1, 0, null],
    ['client_id', 'TEXT', 1, 0, null],
    ['user_uid', 'TEXT', 1, 0, null],
    ['user_email', 'TEXT', 1, 0, null],
    ['scope', 'TEXT', 1, 0, null],
    ['resource', 'TEXT', 1, 0, null],
    ['access_token_hash', 'TEXT', 1, 0, null],
    ['refresh_token_hash', 'TEXT', 0, 0, null],
    ['access_expires_at', 'INTEGER', 1, 0, null],
    ['refresh_expires_at', 'INTEGER', 1, 0, null],
    ['rotated_at', 'INTEGER', 0, 0, null],
    ['revoked_at', 'INTEGER', 0, 0, null],
    ['created_at', 'INTEGER', 1, 0, null],
  ],
};

const requiredOauthUniqueColumns = {
  mcp_oauth_clients: [['client_id']],
  mcp_oauth_codes: [['code_hash']],
  mcp_oauth_tokens: [['id'], ['access_token_hash'], ['refresh_token_hash']],
};

const requiredOauthNamedIndexes = {
  mcp_oauth_codes: {
    idx_mcp_oauth_codes_client_id: ['client_id'],
    idx_mcp_oauth_codes_expires_at: ['expires_at'],
  },
  mcp_oauth_tokens: {
    idx_mcp_oauth_tokens_access_hash: ['access_token_hash'],
    idx_mcp_oauth_tokens_refresh_hash: ['refresh_token_hash'],
    idx_mcp_oauth_tokens_family: ['token_family_id'],
    idx_mcp_oauth_tokens_user_email: ['user_email'],
  },
};

function verifyOauthIndexes(indexes) {
  if (!Array.isArray(indexes)) {
    throw new Error('OAuth 2.1 index metadata is required after migration 0053_mcp_oauth21.sql.');
  }

  const byTable = new Map();
  for (const row of indexes) {
    if (!row || typeof row !== 'object') continue;
    const table = String(row.table_name || '');
    const indexName = String(row.index_name || '');
    const colName = String(row.column_name || '');
    if (!table || !indexName || !colName) continue;
    if (!byTable.has(table)) byTable.set(table, new Map());
    const tableIndexes = byTable.get(table);
    if (!tableIndexes.has(indexName)) {
      tableIndexes.set(indexName, {
        isUnique: Number(row.is_unique) === 1,
        cols: [],
      });
    }
    tableIndexes.get(indexName).cols.push({
      seqno: Number(row.seqno ?? 0),
      name: colName,
    });
  }

  const normalizedCols = (entry) =>
    [...entry.cols].sort((a, b) => a.seqno - b.seqno).map((c) => c.name);

  for (const [table, uniqueSpecs] of Object.entries(requiredOauthUniqueColumns)) {
    const tableIndexes = byTable.get(table);
    if (!tableIndexes || tableIndexes.size === 0) {
      throw new Error(`Missing OAuth indexes on ${table}`);
    }
    for (const expectedCols of uniqueSpecs) {
      const hasUnique = [...tableIndexes.values()].some((entry) => {
        if (!entry.isUnique) return false;
        const cols = normalizedCols(entry);
        return cols.length === expectedCols.length && cols.every((c, i) => c === expectedCols[i]);
      });
      if (!hasUnique) {
        throw new Error(`Missing or non-unique OAuth index on ${table}(${expectedCols.join(', ')})`);
      }
    }
  }

  for (const [table, namedSpecs] of Object.entries(requiredOauthNamedIndexes)) {
    const tableIndexes = byTable.get(table) || new Map();
    for (const [indexName, expectedCols] of Object.entries(namedSpecs)) {
      const entry = tableIndexes.get(indexName);
      if (!entry) {
        throw new Error(`Missing required OAuth index ${indexName} on ${table}(${expectedCols.join(', ')})`);
      }
      const cols = normalizedCols(entry);
      if (cols.length !== expectedCols.length || !cols.every((c, i) => c === expectedCols[i])) {
        throw new Error(`Incompatible OAuth index ${indexName} on ${table}: expected (${expectedCols.join(', ')}), got (${cols.join(', ')})`);
      }
    }
  }
}

export function assessPreflight({ local, applied, schema, indexes, bookmark, postMigration = false }) {
  if (typeof bookmark !== 'string' || !/^[a-zA-Z0-9-]+$/.test(bookmark)) {
    throw new Error('A valid current D1 Time Travel bookmark is required before migration.');
  }
  if (!local.length || new Set(local).size !== local.length || new Set(applied).size !== applied.length) {
    throw new Error('Invalid or duplicate migration inventory.');
  }
  const sorted = [...local].sort();
  if (sorted.some((name, index) => !/^\d{4}_[\w-]+\.sql$/.test(name) || Number(name.slice(0, 4)) !== index + 1)) {
    throw new Error('Local migration history must be contiguous and ordered.');
  }
  const unknown = applied.filter(name => !local.includes(name));
  if (unknown.length) throw new Error(`Remote migrations absent from this revision: ${unknown.join(', ')}`);
  const pending = sorted.filter(name => !applied.includes(name));
  if (applied.some(name => pending.some(missing => missing < name))) {
    throw new Error('Remote migration history contains a gap; do not apply blindly.');
  }
  if (pending.some(name => Number(name.slice(0, 4)) < 25)) {
    throw new Error('Pre-0025 baseline migration history requires separate reconciliation before this rollout.');
  }
  const columns = table => new Set(schema.filter(row => row.table_name === table).map(row => row.column_name));
  for (const [table, required] of Object.entries(requiredColumns)) {
    for (const column of required) {
      if (!columns(table).has(column)) throw new Error(`Missing baseline schema ${table}.${column}`);
    }
  }
  const bioApplied = applied.includes('0025_user_bio.sql');
  if (bioApplied !== columns('users').has('bio')) {
    throw new Error('users.bio / migration 0025 drift: reconcile add-column history safely before rollout.');
  }
  if (bioApplied) {
    const bio = schema.find(row => row.table_name === 'users' && row.column_name === 'bio');
    if (bio.column_type.toUpperCase() !== 'TEXT' || Number(bio.required) !== 1 || bio.default_value !== "''") {
      throw new Error('users.bio does not match the reviewed non-null empty-text contract.');
    }
  }
  for (const [migration, table, fields] of [
    ['0026_user_presence_sessions.sql', 'user_presence_sessions', ['user_id', 'session_id', 'expires_at']],
    ['0029_feedback_reply_persistence.sql', 'feedback_admin_replies', ['message_id', 'reply_text', 'replied_at']],
  ]) {
    if (applied.includes(migration) || columns(table).size) {
      for (const field of fields) {
        if (!columns(table).has(field)) throw new Error(`Incompatible schema ${table}.${field}`);
      }
      if (table === 'user_presence_sessions') {
        for (const [field, type, key] of [['user_id', 'TEXT', 1], ['session_id', 'TEXT', 2], ['expires_at', 'INTEGER', 0]]) {
          const column = schema.find(row => row.table_name === table && row.column_name === field);
          if (column.column_type.toUpperCase() !== type || Number(column.required) !== 1 || Number(column.primary_key) !== key) {
            throw new Error(`Incompatible per-device lease constraint ${table}.${field}`);
          }
        }
      }
    }
  }
  if (postMigration && pending.length) throw new Error(`Migrations remain pending: ${pending.join(', ')}`);
  const oauthApplied = applied.includes('0053_mcp_oauth21.sql');
  const oauthTables = Object.keys(oauthSchema);
  if (!oauthApplied && (oauthTables.some(table => columns(table).size > 0) || (Array.isArray(indexes) && indexes.some(r => oauthTables.includes(r.table_name))))) {
    throw new Error('OAuth 2.1 tables exist before migration 0053_mcp_oauth21.sql is recorded; reconcile safely before rollout.');
  }
  if (oauthApplied || postMigration) {
    for (const [table, spec] of Object.entries(oauthSchema)) {
      if (!columns(table).size) {
        throw new Error(`Missing post-migration OAuth table ${table}`);
      }
      for (const [field, type, req, pk, dflt] of spec) {
        const col = schema.find(row => row.table_name === table && row.column_name === field);
        if (!col) {
          throw new Error(`Incompatible OAuth schema: missing ${table}.${field}`);
        }
        if (
          String(col.column_type || '').toUpperCase() !== type ||
          Number(col.required) !== req ||
          Number(col.primary_key) !== pk ||
          (dflt !== null && col.default_value !== dflt)
        ) {
          throw new Error(`Incompatible OAuth schema constraint on ${table}.${field}`);
        }
      }
    }
    verifyOauthIndexes(indexes);
  }
  return { pending, appliedCount: applied.length, bookmark };
}

function wranglerJson(args) {
  const output = execFileSync(process.execPath, ['node_modules/wrangler/bin/wrangler.js', ...args], {
    encoding: 'utf8', timeout: 120_000, maxBuffer: 8 * 1024 * 1024,
    env: { ...process.env, WRANGLER_SEND_METRICS: 'false', NO_COLOR: '1' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  return JSON.parse(output);
}

function readRows(sql) {
  const response = wranglerJson(['d1', 'execute', 'eve-database', '--remote', '--json', '--command', sql]);
  if (!Array.isArray(response) || response.length !== 1 || response[0].success !== true || !Array.isArray(response[0].results)) {
    throw new Error('D1 did not confirm a successful schema read.');
  }
  return response[0].results;
}

function main() {
  if (!process.env.CLOUDFLARE_API_TOKEN) throw new Error('CLOUDFLARE_API_TOKEN is unavailable.');
  const local = readdirSync('migrations').filter(name => name.endsWith('.sql')).sort();
  // Unlike `migrations list`, these SELECTs cannot create a migration table.
  const applied = readRows('SELECT name FROM d1_migrations ORDER BY id').map(row => row.name);
  const schema = readRows(schemaSql);
  const indexes = readRows(indexSql);
  const recovery = wranglerJson(['d1', 'time-travel', 'info', 'eve-database', '--json']);
  const report = assessPreflight({ local, applied, schema, indexes, bookmark: recovery.bookmark,
    postMigration: process.argv.includes('--post-migration') });
  const summary = { ...report, revision: process.env.GITHUB_SHA ?? 'local', checkedAt: new Date().toISOString(),
    mode: process.argv.includes('--post-migration') ? 'post-migration' : 'read-only-preflight', schema, indexes };
  console.log(JSON.stringify(summary, null, 2));
  if (process.env.GITHUB_STEP_SUMMARY) {
    appendFileSync(process.env.GITHUB_STEP_SUMMARY, `\n### D1 ${summary.mode}\nRevision: ${summary.revision}\n\nApplied: ${report.appliedCount}; pending: ${report.pending.join(', ') || 'none'}\n\nTime Travel recovery bookmark: ${report.bookmark}\n\nNo account records or database dump exported. Bookmark recovery is retention-limited; do not restore without assessing writes since this point.\n`);
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(); } catch (error) {
    console.error(`Production preflight failed: ${error.message}`);
    process.exitCode = 1;
  }
}
