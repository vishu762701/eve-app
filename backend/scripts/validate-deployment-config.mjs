#!/usr/bin/env node
// ============================================================================
// EVE Worker Deployment Configuration Validator (Zero Secret Leakage)
// Mirrors the exact runtime constraints of backend/src/auth.ts and
// backend/src/services/telegramStudentProof.ts without ever printing secret values.
// ============================================================================

import { chmodSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const MIN_STUDENT_JWT_SECRET_LENGTH = 32;

const WEAK_SECRET_SUBSTRINGS = [
  'changeme',
  'change-me',
  'placeholder',
  'your-secret',
  'default-secret',
  'replace-me',
];

const PLACEHOLDER_BOT_TOKEN_SUBSTRINGS = [
  'placeholder',
  'changeme',
  'your-bot-token',
  'replace-me',
];

export const FORBIDDEN_SHARED_SECRET_KEYS = [
  'TELEGRAM_WEBHOOK_SECRET',
  'TELEGRAM_BOT_TOKEN',
  'DIAGNOSTIC_KEY',
  'PREMIUM_WEBHOOK_SECRET',
  'EVE_MCP_SECRET',
];

export const MANDATORY_DEPLOY_SECRET_KEYS = [
  'CLOUDFLARE_API_TOKEN',
  'STUDENT_JWT_SECRET',
  'TELEGRAM_BOT_TOKEN',
  'TELEGRAM_WEBHOOK_SECRET',
  'TELEGRAM_OWNER_ID',
];

export const MANDATORY_PUBLIC_VAR_KEYS = [
  'TELEGRAM_AUTH_BOT_USERNAME',
  'TELEGRAM_AUTH_WEBAPP_URL',
];

export const WORKER_SECRET_KEYS = [
  'STUDENT_JWT_SECRET',
  'TELEGRAM_BOT_TOKEN',
  'TELEGRAM_MEDIA_CHANNEL_ID',
  'TELEGRAM_OWNER_ID',
  'TELEGRAM_WEBHOOK_SECRET',
  'DIAGNOSTIC_KEY',
  'PREMIUM_WEBHOOK_SECRET',
  'OWNER_EMAILS',
  'EVE_MCP_SECRET',
  'GEMINI_API_KEY',
  'GEMINI_API_KEY_1',
  'GEMINI_API_KEY_2',
  'GEMINI_API_KEY_3',
  'GEMINI_API_KEY_4',
  // Optional Dashboard-owned Tavily search keys (omitted from secrets payload when unset)
  'TAVILY_API_KEY',
  'TAVILY_API_KEY_1',
  'TAVILY_API_KEY_2',
];

function trimString(value) {
  return typeof value === 'string' ? value.trim() : '';
}

export function parseWranglerVars(tomlText) {
  const vars = {};
  if (typeof tomlText !== 'string' || !tomlText.trim()) return vars;
  let inVars = false;
  for (const rawLine of tomlText.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    if (/^\[[^\]]+\]$/.test(line)) {
      inVars = line === '[vars]';
      continue;
    }
    if (!inVars) continue;
    const match = line.match(/^([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+)$/);
    if (!match) continue;
    const key = match[1];
    let val = match[2].trim();
    if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
      val = val.slice(1, -1);
    } else {
      val = val.replace(/\s+#.*$/, '').trim();
    }
    vars[key] = val;
  }
  return vars;
}

export function isWeakStudentJwtSecret(secret) {
  if (secret.length < MIN_STUDENT_JWT_SECRET_LENGTH) return true;
  if (/^(.)\1+$/.test(secret)) return true;
  const lower = secret.toLowerCase();
  return WEAK_SECRET_SUBSTRINGS.some((needle) => lower.includes(needle));
}

function isPlaceholderToken(token, extraNeedles = PLACEHOLDER_BOT_TOKEN_SUBSTRINGS) {
  const lower = token.toLowerCase();
  if (extraNeedles.some((needle) => lower === needle || lower.includes(needle))) return true;
  return false;
}

/**
 * Validates deployment configuration for Worker deployment or read-only preflight.
 * NEVER includes secret values in returned errors, warnings, or summary objects.
 */
export function validateDeploymentConfig(env = {}, wranglerVars = {}, options = {}) {
  const mode = options.mode === 'preflight' ? 'preflight' : 'deploy';
  const errors = [];
  const warnings = [];
  const status = {};

  const getPublicVar = (key) => {
    const fromEnv = trimString(env[key]);
    if (fromEnv) return { value: fromEnv, source: 'env' };
    const fromToml = trimString(wranglerVars[key]);
    if (fromToml) return { value: fromToml, source: 'wrangler.toml' };
    return { value: '', source: 'missing' };
  };

  // 1. Cloudflare API token
  const cfToken = trimString(env.CLOUDFLARE_API_TOKEN);
  status.CLOUDFLARE_API_TOKEN = cfToken ? 'configured' : 'missing';
  if (!cfToken) {
    errors.push('CLOUDFLARE_API_TOKEN is missing or empty.');
  }

  // 2. Dedicated STUDENT_JWT_SECRET (mirrors backend/src/auth.ts resolveStudentJwtSecret)
  const studentJwt = trimString(env.STUDENT_JWT_SECRET);
  if (!studentJwt) {
    status.STUDENT_JWT_SECRET = 'missing';
    if (mode === 'deploy') {
      errors.push('STUDENT_JWT_SECRET is missing or empty. Configure a dedicated >=32-character random secret in GitHub Secrets.');
    } else {
      warnings.push('STUDENT_JWT_SECRET is not exposed to read-only preflight (expected if scoped to production environment).');
    }
  } else if (isWeakStudentJwtSecret(studentJwt)) {
    status.STUDENT_JWT_SECRET = 'weak';
    errors.push(`STUDENT_JWT_SECRET fails strength requirements (minimum ${MIN_STUDENT_JWT_SECRET_LENGTH} chars, non-repeating, non-placeholder).`);
  } else {
    const reusedWith = FORBIDDEN_SHARED_SECRET_KEYS.filter((otherKey) => {
      const otherVal = trimString(env[otherKey]);
      return otherVal.length > 0 && otherVal === studentJwt;
    });
    if (reusedWith.length > 0) {
      status.STUDENT_JWT_SECRET = 'reused';
      errors.push(`STUDENT_JWT_SECRET must be dedicated and distinct from: ${reusedWith.join(', ')}.`);
    } else {
      status.STUDENT_JWT_SECRET = 'valid';
    }
  }

  // 3. TELEGRAM_BOT_TOKEN (mirrors telegramStudentProof.ts)
  const botToken = trimString(env.TELEGRAM_BOT_TOKEN);
  if (!botToken) {
    status.TELEGRAM_BOT_TOKEN = 'missing';
    if (mode === 'deploy') {
      errors.push('TELEGRAM_BOT_TOKEN is missing or empty.');
    } else {
      warnings.push('TELEGRAM_BOT_TOKEN is not exposed to read-only preflight.');
    }
  } else if (isPlaceholderToken(botToken)) {
    status.TELEGRAM_BOT_TOKEN = 'placeholder';
    errors.push('TELEGRAM_BOT_TOKEN appears to be a placeholder value.');
  } else if (/\s/.test(botToken) || !botToken.includes(':')) {
    status.TELEGRAM_BOT_TOKEN = 'invalid_format';
    errors.push('TELEGRAM_BOT_TOKEN has an invalid format (expected Telegram bot token format without whitespace).');
  } else {
    status.TELEGRAM_BOT_TOKEN = 'valid';
  }

  // 4. TELEGRAM_WEBHOOK_SECRET
  const webhookSecret = trimString(env.TELEGRAM_WEBHOOK_SECRET);
  if (!webhookSecret) {
    status.TELEGRAM_WEBHOOK_SECRET = 'missing';
    if (mode === 'deploy') {
      errors.push('TELEGRAM_WEBHOOK_SECRET is missing or empty.');
    } else {
      warnings.push('TELEGRAM_WEBHOOK_SECRET is not exposed to read-only preflight.');
    }
  } else if (isPlaceholderToken(webhookSecret, WEAK_SECRET_SUBSTRINGS) || /\s/.test(webhookSecret)) {
    status.TELEGRAM_WEBHOOK_SECRET = 'invalid';
    errors.push('TELEGRAM_WEBHOOK_SECRET must not be a placeholder or contain whitespace.');
  } else {
    status.TELEGRAM_WEBHOOK_SECRET = 'valid';
  }

  // 5. TELEGRAM_OWNER_ID (comma-separated positive numeric Telegram user IDs)
  const ownerIdRaw = trimString(env.TELEGRAM_OWNER_ID);
  if (!ownerIdRaw) {
    status.TELEGRAM_OWNER_ID = 'missing';
    if (mode === 'deploy') {
      errors.push('TELEGRAM_OWNER_ID is missing or empty.');
    } else {
      warnings.push('TELEGRAM_OWNER_ID is not exposed to read-only preflight.');
    }
  } else {
    const ids = ownerIdRaw.split(',').map((s) => s.trim()).filter(Boolean);
    if (!ids.length || ids.some((id) => !/^[1-9]\d{0,15}$/.test(id))) {
      status.TELEGRAM_OWNER_ID = 'invalid_format';
      errors.push('TELEGRAM_OWNER_ID must be one or more comma-separated positive numeric Telegram user IDs.');
    } else {
      status.TELEGRAM_OWNER_ID = 'valid';
    }
  }

  // 6. Public configuration: TELEGRAM_AUTH_BOT_USERNAME (NOT a secret)
  const authBotInfo = getPublicVar('TELEGRAM_AUTH_BOT_USERNAME');
  const cleanBotUsername = authBotInfo.value.replace(/^@+/, '');
  if (!cleanBotUsername) {
    status.TELEGRAM_AUTH_BOT_USERNAME = 'missing';
    if (mode === 'deploy') {
      errors.push('TELEGRAM_AUTH_BOT_USERNAME public variable is missing. Set it in GitHub repository/environment Variables or backend/wrangler.toml [vars].');
    } else {
      warnings.push('TELEGRAM_AUTH_BOT_USERNAME public variable is missing.');
    }
  } else if (!/^[a-zA-Z][a-zA-Z0-9_]{4,31}$/.test(cleanBotUsername)) {
    status.TELEGRAM_AUTH_BOT_USERNAME = 'invalid_format';
    errors.push('TELEGRAM_AUTH_BOT_USERNAME must be a valid Telegram username (5-32 chars, starts with a letter, letters/digits/underscores only).');
  } else {
    status.TELEGRAM_AUTH_BOT_USERNAME = `valid (${authBotInfo.source})`;
    if (!/bot$/i.test(cleanBotUsername)) {
      warnings.push('TELEGRAM_AUTH_BOT_USERNAME does not end with "bot"; verify this is the real BotFather bot username.');
    }
  }

  // 7. Public configuration: TELEGRAM_AUTH_WEBAPP_URL (NOT a secret)
  const webAppInfo = getPublicVar('TELEGRAM_AUTH_WEBAPP_URL');
  if (!webAppInfo.value) {
    status.TELEGRAM_AUTH_WEBAPP_URL = 'missing';
    if (mode === 'deploy') {
      errors.push('TELEGRAM_AUTH_WEBAPP_URL public variable is missing. Set it in GitHub repository/environment Variables or backend/wrangler.toml [vars].');
    } else {
      warnings.push('TELEGRAM_AUTH_WEBAPP_URL public variable is missing.');
    }
  } else {
    let parsedUrl = null;
    try {
      parsedUrl = new URL(webAppInfo.value);
    } catch {
      parsedUrl = null;
    }
    if (
      !parsedUrl ||
      parsedUrl.protocol !== 'https:' ||
      !parsedUrl.hostname ||
      Boolean(parsedUrl.username) ||
      Boolean(parsedUrl.password) ||
      /\s/.test(webAppInfo.value)
    ) {
      status.TELEGRAM_AUTH_WEBAPP_URL = 'invalid_url';
      errors.push('TELEGRAM_AUTH_WEBAPP_URL must be a valid public https:// URL without embedded credentials or whitespace.');
    } else {
      status.TELEGRAM_AUTH_WEBAPP_URL = `valid (${webAppInfo.source})`;
    }
  }

  // Optional secret status inventory (never print values, never fail on optional absence)
  for (const key of WORKER_SECRET_KEYS) {
    if (!(key in status)) {
      status[key] = trimString(env[key]) ? 'configured' : 'unset';
    }
  }

  return {
    ok: errors.length === 0,
    mode,
    errors,
    warnings,
    status,
    publicVars: {
      TELEGRAM_AUTH_BOT_USERNAME: cleanBotUsername,
      TELEGRAM_AUTH_WEBAPP_URL: webAppInfo.value,
    },
  };
}

/**
 * Builds the non-empty secret payload for atomic `wrangler deploy --secrets-file`.
 * Omits empty/unset keys so existing production secrets are never overwritten with empty values.
 */
export function buildNonEmptySecretsPayload(env = {}) {
  const payload = {};
  for (const key of WORKER_SECRET_KEYS) {
    const val = typeof env[key] === 'string' ? env[key].trim() : '';
    if (val) {
      payload[key] = val;
    }
  }
  return payload;
}

function parseCliArgs(argv) {
  const opts = { mode: 'deploy', wranglerPath: 'wrangler.toml', writeSecretsFile: '' };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--mode' && argv[i + 1]) {
      opts.mode = argv[++i];
    } else if (arg.startsWith('--mode=')) {
      opts.mode = arg.slice('--mode='.length);
    } else if (arg === '--wrangler' && argv[i + 1]) {
      opts.wranglerPath = argv[++i];
    } else if (arg === '--write-secrets-file' && argv[i + 1]) {
      opts.writeSecretsFile = argv[++i];
    } else if (arg.startsWith('--write-secrets-file=')) {
      opts.writeSecretsFile = arg.slice('--write-secrets-file='.length);
    }
  }
  return opts;
}

function main() {
  const opts = parseCliArgs(process.argv.slice(2));
  let wranglerVars = {};
  try {
    const toml = readFileSync(opts.wranglerPath, 'utf8');
    wranglerVars = parseWranglerVars(toml);
  } catch {
    wranglerVars = {};
  }

  const result = validateDeploymentConfig(process.env, wranglerVars, { mode: opts.mode });
  const safeReport = {
    ok: result.ok,
    mode: result.mode,
    status: result.status,
    warnings: result.warnings,
    errors: result.errors,
  };
  console.log(JSON.stringify(safeReport, null, 2));

  if (!result.ok) {
    for (const err of result.errors) {
      console.error(`::error title=Deployment Config Validation Failed::${err}`);
    }
    process.exitCode = 1;
    return;
  }

  if (opts.writeSecretsFile) {
    const payload = buildNonEmptySecretsPayload(process.env);
    writeFileSync(opts.writeSecretsFile, JSON.stringify(payload), { encoding: 'utf8', mode: 0o600 });
    chmodSync(opts.writeSecretsFile, 0o600);
    console.log(`Prepared atomic secrets file with ${Object.keys(payload).length} non-empty binding(s): ${Object.keys(payload).join(', ')}`);
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main();
}
