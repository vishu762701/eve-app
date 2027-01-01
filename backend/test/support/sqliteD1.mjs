import { DatabaseSync } from 'node:sqlite';
import { readdirSync, readFileSync } from 'node:fs';

/** Executes real migrations/SQL. Batches are synchronous transactions like D1. */
export function isolatedD1(options = {}) {
  const sqlite = new DatabaseSync(':memory:');
  sqlite.exec('PRAGMA foreign_keys=ON');
  const dir = new URL('../../migrations/', import.meta.url);
  for (const file of readdirSync(dir).filter(f=>f.endsWith('.sql')).sort()) sqlite.exec(readFileSync(new URL(file,dir),'utf8'));
  const meter = options.meter ? {
    statements: 0,
    batches: 0,
    batchMembers: 0,
    rowChanges: 0,
    maxBinds: 0,
    events: [],
    reset() {
      this.statements = 0;
      this.batches = 0;
      this.batchMembers = 0;
      this.rowChanges = 0;
      this.maxBinds = 0;
      this.events = [];
    },
  } : null;
  const record = (sql, values, changes, inBatch) => {
    if (!meter) return;
    meter.statements++;
    if (values.length > meter.maxBinds) meter.maxBinds = values.length;
    if (changes > 0) meter.rowChanges += changes;
    if (inBatch) meter.batchMembers++;
    meter.events.push({
      sql: String(sql).replace(/\s+/g, ' ').trim().slice(0, 120),
      binds: values.length,
      changes: changes || 0,
      inBatch: Boolean(inBatch),
    });
  };
  const d1 = {
    prepare(sql) {
      const make = (values=[]) => ({
        bind(...args) { return make(args); },
        execute(inBatch = false) {
          const r=sqlite.prepare(sql).run(...values);
          record(sql, values, r.changes, inBatch);
          return {meta:{changes:r.changes}};
        },
        async run() { return this.execute(false); },
        async first() {
          const row = sqlite.prepare(sql).get(...values) || null;
          record(sql, values, 0, false);
          return row;
        },
        async all() {
          const rows = sqlite.prepare(sql).all(...values);
          record(sql, values, 0, false);
          return {results: rows};
        }
      });
      return make();
    },
    async batch(statements) {
      if (meter) meter.batches++;
      sqlite.exec('BEGIN');
      try { const result=statements.map(s=>s.execute(true)); sqlite.exec('COMMIT'); return result; }
      catch(error) { sqlite.exec('ROLLBACK'); throw error; }
    }
  };
  return meter ? {sqlite,d1,meter} : {sqlite,d1};
}
