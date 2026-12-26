import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  FORBIDDEN_SHARED_SECRET_KEYS,
  buildNonEmptySecretsPayload,
  parseWranglerVars,
  validateDeploymentConfig,
} from '../scripts/validate-deployment-config.mjs';

const VALID_JWT_SECRET = 'synth-student-jwt-secret-key-9f3a7b2c1d4e8f60';
const VALID_BOT_TOKEN = '123456789:SYNTHETIC_BOT_TOKEN_VALUE_FOR_TEST_ONLY';
const VALID_WEBHOOK_SECRET = 'synth-webhook-secret-token-7a8b9c0d1e2f';
const VALID_OWNER_ID = '987654321';
const VALID_DIAG_KEY = 'synth-diagnostic-key-test-only';

function makeValidEnv(overrides = {}) {
  return {
    CLOUDFLARE_API_TOKEN: 'synth-cf-token-value',
    STUDENT_JWT_SECRET: VALID_JWT_SECRET,
    TELEGRAM_BOT_TOKEN: VALID_BOT_TOKEN,
    TELEGRAM_WEBHOOK_SECRET: VALID_WEBHOOK_SECRET,
    TELEGRAM_OWNER_ID: VALID_OWNER_ID,
    TELEGRAM_AUTH_BOT_USERNAME: 'EveAuthTestBot',
    TELEGRAM_AUTH_WEBAPP_URL: 'https://eve-auth.example.com/webapp',
    DIAGNOSTIC_KEY: VALID_DIAG_KEY,
    ...overrides,
  };
}

test('validateDeploymentConfig accepts healthy configuration and never leaks secret values', () => {
  const env = makeValidEnv({ GEMINI_API_KEY: '' });
  const res = validateDeploymentConfig(env, {}, { mode: 'deploy' });
  assert.equal(res.ok, true);
  assert.deepEqual(res.errors, []);
  assert.equal(res.status.STUDENT_JWT_SECRET, 'valid');
  assert.equal(res.status.TELEGRAM_BOT_TOKEN, 'valid');
  assert.equal(res.status.TELEGRAM_AUTH_BOT_USERNAME, 'valid (env)');
  assert.equal(res.status.TELEGRAM_AUTH_WEBAPP_URL, 'valid (env)');

  const serialized = JSON.stringify(res);
  for (const secretVal of [VALID_JWT_SECRET, VALID_BOT_TOKEN, VALID_WEBHOOK_SECRET, VALID_DIAG_KEY]) {
    assert.equal(serialized.includes(secretVal), false, 'Validator output must never include raw secret values');
  }

  const payload = buildNonEmptySecretsPayload(env);
  assert.equal('GEMINI_API_KEY' in payload, false, 'Empty secret must be omitted to preserve existing remote secret');
  assert.equal(payload.STUDENT_JWT_SECRET, VALID_JWT_SECRET);
});

test('validateDeploymentConfig rejects missing, weak, placeholder, and reused STUDENT_JWT_SECRET', () => {
  const missing = validateDeploymentConfig(makeValidEnv({ STUDENT_JWT_SECRET: '' }), {}, { mode: 'deploy' });
  assert.equal(missing.ok, false);
  assert.equal(missing.status.STUDENT_JWT_SECRET, 'missing');

  for (const weak of [
    'short-secret',
    'a'.repeat(40),
    'changeme-' + 'x'.repeat(30),
    'your-secret-' + 'y'.repeat(30),
    'placeholder-' + 'z'.repeat(30),
  ]) {
    const res = validateDeploymentConfig(makeValidEnv({ STUDENT_JWT_SECRET: weak }), {}, { mode: 'deploy' });
    assert.equal(res.ok, false, `Expected weak secret rejected: ${weak.slice(0, 12)}`);
    assert.equal(res.status.STUDENT_JWT_SECRET, 'weak');
    assert.equal(JSON.stringify(res).includes(weak), false);
  }

  for (const otherKey of FORBIDDEN_SHARED_SECRET_KEYS) {
    const shared = 'shared-strong-value-0123456789abcdef-test';
    const res = validateDeploymentConfig(
      makeValidEnv({ STUDENT_JWT_SECRET: shared, [otherKey]: shared }),
      {},
      { mode: 'deploy' }
    );
    assert.equal(res.ok, false, `Expected reuse with ${otherKey} rejected`);
    assert.equal(res.status.STUDENT_JWT_SECRET, 'reused');
    assert.match(res.errors.join(' '), new RegExp(otherKey));
    assert.equal(JSON.stringify(res).includes(shared), false);
  }
});

test('validateDeploymentConfig enforces Telegram auth secret and public var contracts', () => {
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_BOT_TOKEN: '' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_BOT_TOKEN: 'placeholder' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_WEBHOOK_SECRET: '' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_OWNER_ID: 'not-a-number' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_AUTH_BOT_USERNAME: '' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_AUTH_BOT_USERNAME: 'bad' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_AUTH_WEBAPP_URL: '' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_AUTH_WEBAPP_URL: 'http://insecure.example.com' }), {}, { mode: 'deploy' }).ok, false);
  assert.equal(validateDeploymentConfig(makeValidEnv({ TELEGRAM_AUTH_WEBAPP_URL: 'https://user:pass@example.com' }), {}, { mode: 'deploy' }).ok, false);

  // Public vars sourced from wrangler.toml [vars] are accepted when env vars are absent
  const parsedVars = parseWranglerVars(`
    [vars]
    TELEGRAM_AUTH_BOT_USERNAME = "EveTomlBot"
    TELEGRAM_AUTH_WEBAPP_URL = "https://eve.example.com/auth"
  `);
  const fromToml = validateDeploymentConfig(
    makeValidEnv({ TELEGRAM_AUTH_BOT_USERNAME: '', TELEGRAM_AUTH_WEBAPP_URL: '' }),
    parsedVars,
    { mode: 'deploy' }
  );
  assert.equal(fromToml.ok, true);
  assert.equal(fromToml.status.TELEGRAM_AUTH_BOT_USERNAME, 'valid (wrangler.toml)');
  assert.equal(fromToml.status.TELEGRAM_AUTH_WEBAPP_URL, 'valid (wrangler.toml)');

  // Read-only preflight reports missing environment-scoped secrets as warnings without failing deploy validation
  const preflight = validateDeploymentConfig({ CLOUDFLARE_API_TOKEN: 'cf-only' }, parsedVars, { mode: 'preflight' });
  assert.equal(preflight.ok, true);
  assert.equal(preflight.status.STUDENT_JWT_SECRET, 'missing');
  assert.ok(preflight.warnings.length >= 1);
});

test('validate-deployment-config CLI writes mode-0600 JSON bundle with non-empty secrets only', () => {
  const scratch = mkdtempSync(join(tmpdir(), 'eve-deploy-cfg-'));
  try {
    const outFile = join(scratch, 'secrets.json');
    const scriptPath = new URL('../scripts/validate-deployment-config.mjs', import.meta.url).pathname;
    const res = spawnSync(process.execPath, [scriptPath, '--mode=deploy', '--wrangler', '/nonexistent.toml', '--write-secrets-file', outFile], {
      env: { ...makeValidEnv({ GEMINI_API_KEY: '' }), PATH: process.env.PATH },
      encoding: 'utf8',
    });
    assert.equal(res.status, 0, res.stderr);
    assert.equal(res.stdout.includes(VALID_JWT_SECRET), false);
    const mode = statSync(outFile).mode & 0o777;
    assert.equal(mode, 0o600);
    const written = JSON.parse(readFileSync(outFile, 'utf8'));
    assert.equal(written.STUDENT_JWT_SECRET, VALID_JWT_SECRET);
    assert.equal('GEMINI_API_KEY' in written, false);
    assert.equal('TELEGRAM_AUTH_BOT_USERNAME' in written, false, 'Public vars must not be mixed into secrets file');
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test('deploy-worker.yml validates config before migrations and deploys secrets atomically', () => {
  const workflow = readFileSync(new URL('../../.github/workflows/deploy-worker.yml', import.meta.url), 'utf8');
  const validateIdx = workflow.indexOf('- name: Validate deployment configuration before D1 migrations');
  const migrateIdx = workflow.indexOf('- name: Apply D1 Migrations');
  const atomicDeployIdx = workflow.indexOf('wrangler deploy --secrets-file');
  const cleanupIdx = workflow.indexOf('- name: Clean up temporary Worker secrets bundle');

  assert.ok(validateIdx > 0, 'Pre-migration config validation step must exist');
  assert.ok(migrateIdx > validateIdx, 'Config validation must run BEFORE Apply D1 Migrations');
  assert.ok(atomicDeployIdx > migrateIdx, 'Atomic deploy must run after migration verification');
  assert.ok(cleanupIdx > atomicDeployIdx, 'Secrets bundle cleanup must follow deploy');
  assert.doesNotMatch(workflow, /wrangler secret put/, 'Sequential wrangler secret put must not remain');
  assert.match(workflow, /STUDENT_JWT_SECRET:\s*\$\{\{\s*secrets\.STUDENT_JWT_SECRET\s*\}\}/);
  assert.match(workflow, /TELEGRAM_AUTH_BOT_USERNAME:\s*\$\{\{\s*vars\.TELEGRAM_AUTH_BOT_USERNAME\s*\}\}/);
  assert.match(workflow, /TELEGRAM_AUTH_WEBAPP_URL:\s*\$\{\{\s*vars\.TELEGRAM_AUTH_WEBAPP_URL\s*\}\}/);
  assert.doesNotMatch(workflow, /TELEGRAM_AUTH_BOT_USERNAME:\s*\$\{\{\s*secrets\./);
  assert.doesNotMatch(workflow, /TELEGRAM_AUTH_WEBAPP_URL:\s*\$\{\{\s*secrets\./);
  assert.match(workflow, /SMOKE_REQUIRE_APP_CONFIG:\s*'1'/);

  // Read-only preflight job must never mutate production
  const preflightBlock = workflow.match(/^\s{2}preflight:\n([\s\S]*?)(?=^\s{2}deploy:)/m)?.[1] ?? '';
  assert.doesNotMatch(preflightBlock, /migrations apply|wrangler deploy|wrangler secret/);
});

async function withMockWorker(handler, fn) {
  const server = http.createServer(handler);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  const url = `http://127.0.0.1:${addr.port}`;
  try {
    await fn(url);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

async function runSmoke(workerUrl, extraEnv = {}) {
  const { spawn } = await import('node:child_process');
  const scriptPath = new URL('../scripts/smoke-test.sh', import.meta.url).pathname;
  return new Promise((resolve) => {
    const child = spawn('bash', [scriptPath], {
      env: {
        PATH: process.env.PATH,
        WORKER_URL: workerUrl,
        SMOKE_NO_RETRY_SLEEP: '1',
        SMOKE_CONNECT_TIMEOUT: '1',
        SMOKE_MAX_TIME: '2',
        SMOKE_REQUIRE_APP_CONFIG: '1',
        ...extraEnv,
      },
    });
    let stdout = '';
    let stderr = '';
    child.stdout.on('data', (d) => { stdout += d.toString(); });
    child.stderr.on('data', (d) => { stderr += d.toString(); });
    child.on('close', (status) => resolve({ status, stdout, stderr }));
  });
}

function defaultOkHandler(overrides = {}) {
  return (req, res) => {
    const key = `${req.method} ${req.url}`;
    if (overrides[key]) {
      return overrides[key](req, res);
    }
    res.setHeader('Content-Type', 'application/json');
    if (req.url === '/api/health') {
      res.writeHead(200);
      return res.end(JSON.stringify({ status: 'ok' }));
    }
    if (req.url === '/api/app-config') {
      res.writeHead(200);
      return res.end(JSON.stringify({
        success: true,
        data: { telegramAuthBotUsername: 'EveTestBot', telegramAuthWebAppUrl: 'https://eve.example.com/auth' },
      }));
    }
    if (['/api/banners', '/api/app-content/terms', '/api/app-content/privacy'].includes(req.url)) {
      res.writeHead(200);
      return res.end(JSON.stringify({ success: true, data: [] }));
    }
    if (req.url === '/api/diag/d1') {
      if (req.headers['x-diagnostic-key'] === VALID_DIAG_KEY) {
        res.writeHead(200);
        return res.end(JSON.stringify({ success: true, readOnlyTest: 'PASS' }));
      }
      res.writeHead(401);
      return res.end(JSON.stringify({ success: false, code: 'AUTH_REQUIRED' }));
    }
    if (req.url === '/api/diag/storage') {
      if (req.headers['x-diagnostic-key'] === VALID_DIAG_KEY) {
        res.writeHead(200);
        return res.end(JSON.stringify({ success: true, bannerUpload: 'PASS' }));
      }
      res.writeHead(401);
      return res.end(JSON.stringify({ success: false, code: 'AUTH_REQUIRED' }));
    }
    res.writeHead(401);
    res.end(JSON.stringify({ success: false, code: 'AUTH_REQUIRED' }));
  };
}

test('smoke-test.sh passes healthy worker and distinguishes 503 signing unavailable, 403, missing config, and network failure', async () => {
  // 1. Healthy worker with DIAGNOSTIC_KEY
  await withMockWorker(defaultOkHandler(), async (url) => {
    const res = await runSmoke(url, { DIAGNOSTIC_KEY: VALID_DIAG_KEY });
    assert.equal(res.status, 0, res.stdout + res.stderr);
    assert.match(res.stdout, /correctly rejected with HTTP 401/);
    assert.match(res.stdout, /read-only probe passed/);
    const nonMaskLines = res.stdout.split('\n').filter((line) => !line.startsWith('::add-mask::')).join('\n');
    assert.equal(nonMaskLines.includes(VALID_DIAG_KEY), false);
  });

  // 2. Forged HS256 JWT returns 503 SESSION_SIGNING_UNAVAILABLE -> MUST fail explicitly
  await withMockWorker(
    defaultOkHandler({
      'GET /api/attempts': (_req, res) => {
        res.writeHead(503, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ success: false, code: 'SESSION_SIGNING_UNAVAILABLE' }));
      },
    }),
    async (url) => {
      const res = await runSmoke(url);
      assert.equal(res.status, 1);
      assert.match(res.stdout, /SESSION_SIGNING_UNAVAILABLE/);
      assert.match(res.stdout, /STUDENT_JWT_SECRET/);
    }
  );

  // 3. Authorization denial (403) distinguished from 401 authentication rejection
  await withMockWorker(
    defaultOkHandler({
      'GET /api/attempts': (_req, res) => {
        res.writeHead(403, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ success: false, code: 'ADMIN_REQUIRED' }));
      },
    }),
    async (url) => {
      const res = await runSmoke(url);
      assert.equal(res.status, 1);
      assert.match(res.stdout, /HTTP 403 authorization denial/);
    }
  );

  // 4. Missing public Telegram auth config in /api/app-config fails smoke test
  await withMockWorker(
    defaultOkHandler({
      'GET /api/app-config': (_req, res) => {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ success: true, data: {} }));
      },
    }),
    async (url) => {
      const res = await runSmoke(url);
      assert.equal(res.status, 1);
      assert.match(res.stdout, /missing Telegram auth public config/);
    }
  );

  // 5. Unreachable endpoint reports network transport error clearly
  const deadRes = await runSmoke('http://127.0.0.1:1');
  assert.equal(deadRes.status, 1);
  assert.match(deadRes.stdout, /NETWORK_(?:ERROR|TIMEOUT)/);
});

test('smoke-test.sh bounded /api/app-config readiness handles transient delays, strict contract, and permanent failures', async () => {
  const validConfigPayload = JSON.stringify({
    success: true,
    data: {
      telegramAuthBotUsername: 'eve_media_vault_bot',
      telegramAuthWebAppUrl: 'https://eve-backend.anyqueairdrop.workers.dev/student-auth',
    },
  });

  // 1. Valid first response succeeds with exactly 1 request and 0 errors
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(validConfigPayload);
        },
      }),
      async (url) => {
        const started = Date.now();
        const res = await runSmoke(url);
        assert.equal(res.status, 0, res.stdout + res.stderr);
        assert.equal(count, 1);
        assert.match(res.stdout, /attempts=1\/6/);
        assert.doesNotMatch(res.stdout, /::error title=App Config Check::/);
        assert.ok(Date.now() - started < 5000, 'Expected fast deterministic run without sleep');
      }
    );
  }

  // 2. Initially missing both fields -> valid on attempt 3 (0 final failures, no ::error::)
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(200, { 'Content-Type': 'application/json' });
          if (count < 3) {
            return res.end(JSON.stringify({ success: true, data: {} }));
          }
          res.end(validConfigPayload);
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 0, res.stdout + res.stderr);
        assert.equal(count, 3);
        assert.match(res.stdout, /Attempt 1\/6 .*missing\(bot=false,url=false\)/);
        assert.match(res.stdout, /attempts=3\/6/);
        assert.doesNotMatch(res.stdout, /::error title=App Config Check::/);
      }
    );
  }

  // 3. Partial config (bot only -> url only -> both) recovers cleanly
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(200, { 'Content-Type': 'application/json' });
          if (count === 1) {
            return res.end(JSON.stringify({ success: true, data: { telegramAuthBotUsername: 'eve_media_vault_bot' } }));
          }
          if (count === 2) {
            return res.end(JSON.stringify({ success: true, data: { telegramAuthWebAppUrl: 'https://eve.example.com/student-auth' } }));
          }
          res.end(validConfigPayload);
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 0, res.stdout + res.stderr);
        assert.equal(count, 3);
        assert.match(res.stdout, /missing\(bot=true,url=false\)/);
        assert.match(res.stdout, /missing\(bot=false,url=true\)/);
        assert.doesNotMatch(res.stdout, /::error title=App Config Check::/);
      }
    );
  }

  // 4. Temporary HTTP 503 followed by HTTP 200 recovers cleanly
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.setHeader('Content-Type', 'application/json');
          if (count === 1) {
            res.writeHead(503);
            return res.end(JSON.stringify({ success: false, code: 'EDGE_WARMING' }));
          }
          res.writeHead(200);
          res.end(validConfigPayload);
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 0, res.stdout + res.stderr);
        assert.equal(count, 2);
        assert.match(res.stdout, /HTTP 503 code=EDGE_WARMING/);
        assert.doesNotMatch(res.stdout, /::error title=App Config Check::/);
      }
    );
  }

  // 5. Transient transport failure (socket reset) followed by recovery
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (req, res) => {
          count++;
          if (count === 1) {
            req.socket.destroy();
            return;
          }
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(validConfigPayload);
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 0, res.stdout + res.stderr);
        assert.equal(count, 2);
        assert.match(res.stdout, /NETWORK_(?:ERROR|TIMEOUT)/);
        assert.doesNotMatch(res.stdout, /::error title=App Config Check::/);
      }
    );
  }

  // 6. Permanently missing config exhausts 6 attempts and records exactly 1 final failure
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ success: true, data: {} }));
        },
      }),
      async (url) => {
        const started = Date.now();
        const res = await runSmoke(url);
        assert.equal(res.status, 1);
        assert.equal(count, 6);
        assert.match(res.stdout, /::error title=App Config Check::FAIL .*attempts=6\/6/);
        assert.match(res.stdout, /encountered 1 failure\(s\)\./);
        assert.equal((res.stdout.match(/::error title=App Config Check::/g) || []).length, 1);
        assert.ok(Date.now() - started < 5000, 'Expected zero sleep when SMOKE_NO_RETRY_SLEEP=1');
      }
    );
  }

  // 7. Malformed JSON fails immediately in 1 attempt (never false success)
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end('{not-valid-json');
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 1);
        assert.equal(count, 1);
        assert.match(res.stdout, /parse_error/);
        assert.match(res.stdout, /encountered 1 failure\(s\)\./);
      }
    );
  }

  // 8. Invalid non-HTTPS URL fails immediately in 1 attempt
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({
            success: true,
            data: {
              telegramAuthBotUsername: 'eve_media_vault_bot',
              telegramAuthWebAppUrl: 'http://insecure.example.com/student-auth',
            },
          }));
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 1);
        assert.equal(count, 1);
        assert.match(res.stdout, /invalid\(bot=true,url=false\)/);
        assert.match(res.stdout, /encountered 1 failure\(s\)\./);
      }
    );
  }

  // 9. Permanent HTTP 401 and 403 fail immediately in 1 attempt (no retry)
  for (const statusCode of [401, 403]) {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(statusCode, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ success: false, code: 'AUTH_DENIED' }));
        },
      }),
      async (url) => {
        const res = await runSmoke(url);
        assert.equal(res.status, 1);
        assert.equal(count, 1, `Expected HTTP ${statusCode} not to be retried`);
        assert.match(res.stdout, new RegExp(`HTTP ${statusCode} code=AUTH_DENIED`));
        assert.match(res.stdout, /encountered 1 failure\(s\)\./);
      }
    );
  }

  // 10. Disabled optional app-config check skips /api/app-config completely (0 requests)
  {
    let count = 0;
    await withMockWorker(
      defaultOkHandler({
        'GET /api/app-config': (_req, res) => {
          count++;
          res.writeHead(500, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ success: false }));
        },
      }),
      async (url) => {
        const res = await runSmoke(url, { SMOKE_REQUIRE_APP_CONFIG: '0' });
        assert.equal(res.status, 0, res.stdout + res.stderr);
        assert.equal(count, 0);
        assert.doesNotMatch(res.stdout, /2b\. PUBLIC/);
      }
    );
  }
});
