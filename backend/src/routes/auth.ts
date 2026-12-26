// ============================================================================
// Auth & User Profile Routes
// ============================================================================

import { Hono } from "hono";
import { hasStudentJwtSecret, isOwnerEmail, signStudentSessionToken } from "../auth";
import { verifyAndConsumeTelegramStudentProof } from "../services/telegramStudentProof";
import { AssetStorage } from "../storage";
import { AuthUser, Env, UserRow } from "../types";
import {
  buildAvatarProxyUrl,
  extractStorageAvatarKey,
  getCachedTableColumns,
  parseAvatarUploadPayload,
} from "../util/avatarMedia";
import { serveCachedStorageMedia } from "../util/mediaCache";
import {
  dbPwdToApi,
  normalizeCategory,
  normalizePhoneDigits,
  parseNullablePwdInput,
  sanitizeStudentPhotoUrl,
} from "../util/studentProfile";

export const authRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

interface UsersProfileColumns {
  hasTelegramUserId: boolean;
  hasTelegramUsername: boolean;
  hasPhone: boolean;
  hasPhoneDigits: boolean;
  hasUsername: boolean;
  hasBio: boolean;
  hasPwd: boolean;
  hasPhotoUrl: boolean;
  hasAppVersion: boolean;
  hasSuspensionReason: boolean;
  hasFcmTokenMeta: boolean;
}

async function getUsersProfileColumns(db: D1Database): Promise<UsersProfileColumns> {
  const rawCols = await getCachedTableColumns(db, "users");
  const names = new Set<string>();
  for (const col of rawCols) {
    names.add(String(col || "").toLowerCase());
  }
  return {
    hasTelegramUserId: names.has("telegram_user_id"),
    hasTelegramUsername: names.has("telegram_username"),
    hasPhone: names.has("phone"),
    hasPhoneDigits: names.has("phone_digits"),
    hasUsername: names.has("username"),
    hasBio: names.has("bio"),
    hasPwd: names.has("pwd"),
    hasPhotoUrl: names.has("photo_url"),
    hasAppVersion: names.has("app_version"),
    hasSuspensionReason: names.has("suspension_reason"),
    hasFcmTokenMeta: names.has("fcm_token_updated_at"),
  };
}

function parseOptionalSyncPhone(
  raw: unknown
): { provided: boolean; valid: boolean; value: string; error?: string } {
  if (raw === undefined) {
    return { provided: false, valid: true, value: "" };
  }
  if (raw === null || raw === "") {
    return { provided: true, valid: true, value: "" };
  }
  if (typeof raw !== "string") {
    return { provided: true, valid: false, value: "", error: "phone must be a string" };
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return { provided: true, valid: true, value: "" };
  }
  if (trimmed.length > 32 || !/^\+?[0-9 ()-]+$/.test(trimmed)) {
    return { provided: true, valid: false, value: "", error: "Please enter a valid phone number (7-15 digits)" };
  }
  const digits = trimmed.replace(/[^0-9]/g, "");
  if (digits.length < 7 || digits.length > 15) {
    return { provided: true, valid: false, value: "", error: "Please enter a valid phone number (7-15 digits)" };
  }
  return { provided: true, valid: true, value: `+${digits}` };
}

function parseOptionalSyncBio(
  raw: unknown
): { provided: boolean; valid: boolean; value: string; error?: string } {
  if (raw === undefined) {
    return { provided: false, valid: true, value: "" };
  }
  if (raw === null || raw === "") {
    return { provided: true, valid: true, value: "" };
  }
  if (typeof raw !== "string") {
    return { provided: true, valid: false, value: "", error: "bio must be a string" };
  }
  const trimmed = raw.trim();
  if (trimmed.length > 160) {
    return { provided: true, valid: false, value: "", error: "bio must be at most 160 characters" };
  }
  return { provided: true, valid: true, value: trimmed };
}

function parseOptionalTelegramUserId(
  raw: unknown
): { provided: boolean; valid: boolean; value: string; error?: string } {
  if (raw === undefined) {
    return { provided: false, valid: true, value: "" };
  }
  if (raw === null || raw === "") {
    return { provided: true, valid: true, value: "" };
  }
  if (typeof raw !== "string" && typeof raw !== "number") {
    return { provided: true, valid: false, value: "", error: "telegramUserId must be a string or number" };
  }
  if (typeof raw === "number" && (!Number.isSafeInteger(raw) || raw <= 0)) {
    return { provided: true, valid: false, value: "", error: "telegramUserId must be a valid positive numeric ID" };
  }
  const trimmed = String(raw).trim();
  if (!trimmed) {
    return { provided: true, valid: true, value: "" };
  }
  if (!/^[1-9]\d{0,15}$/.test(trimmed)) {
    return { provided: true, valid: false, value: "", error: "telegramUserId must be a canonical positive numeric ID" };
  }
  return { provided: true, valid: true, value: trimmed };
}

function parseOptionalTelegramUsername(
  raw: unknown
): { provided: boolean; valid: boolean; value: string; error?: string } {
  if (raw === undefined) {
    return { provided: false, valid: true, value: "" };
  }
  if (raw === null || raw === "") {
    return { provided: true, valid: true, value: "" };
  }
  if (typeof raw !== "string") {
    return { provided: true, valid: false, value: "", error: "telegramUsername must be a string" };
  }
  const cleaned = raw.trim().replace(/^@+/, "").trim();
  if (!cleaned) {
    return { provided: true, valid: true, value: "" };
  }
  if (cleaned.length > 64 || !/^[a-zA-Z0-9_]{3,64}$/.test(cleaned)) {
    return {
      provided: true,
      valid: false,
      value: "",
      error: "telegramUsername must be 3-64 letters, numbers, or underscores",
    };
  }
  return { provided: true, valid: true, value: cleaned };
}

const AMBIGUOUS_AUTH_FIELDS = ["uid", "userId", "expectedUid", "role", "isAdmin", "isOwner", "emailVerified", "disabled"];

// POST /api/auth/telegram-student-session - Issue a v2 HS256 student JWT strictly after verifying Telegram WebApp initData proof
authRoutes.post("/telegram-student-session", async (c) => {
  c.header("Cache-Control", "no-store");

  if (!hasStudentJwtSecret(c.env)) {
    return c.json(
      {
        success: false,
        code: "SESSION_SIGNING_UNAVAILABLE",
        error: "Student session service is temporarily unavailable.",
      },
      503
    );
  }

  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, code: "INVALID_REQUEST", error: "A JSON body with telegramInitData is required." }, 400);
  }

  // Reject ambiguous or privilege-bearing fields in session exchange requests.
  for (const field of AMBIGUOUS_AUTH_FIELDS) {
    if (Object.hasOwn(body, field)) {
      return c.json(
        {
          success: false,
          code: "INVALID_AUTH_FIELDS",
          error: `Field '${field}' is not accepted during Telegram session exchange.`,
        },
        400
      );
    }
  }
  if (Object.hasOwn(body, "telegramUserId") && Object.hasOwn(body, "telegram_user_id")) {
    return c.json(
      {
        success: false,
        code: "AMBIGUOUS_IDENTITY",
        error: "Conflicting Telegram identity fields supplied.",
      },
      400
    );
  }
  if (Object.hasOwn(body, "telegramInitData") && Object.hasOwn(body, "initData")) {
    return c.json(
      {
        success: false,
        code: "AMBIGUOUS_PROOF",
        error: "Provide only one Telegram identity proof field.",
      },
      400
    );
  }
  if (Object.hasOwn(body, "username") && Object.hasOwn(body, "telegramUsername")) {
    return c.json(
      {
        success: false,
        code: "AMBIGUOUS_PROFILE_FIELDS",
        error: "Provide only one username field.",
      },
      400
    );
  }

  const headerInitData = c.req.header("X-Telegram-Init-Data") || c.req.header("x-telegram-init-data");
  const bodyInitData = body.telegramInitData !== undefined ? body.telegramInitData : body.initData;
  if (headerInitData !== undefined && bodyInitData !== undefined) {
    return c.json(
      {
        success: false,
        code: "AMBIGUOUS_PROOF",
        error: "Provide Telegram proof in either the request body or header, not both.",
      },
      400
    );
  }
  const rawInitData = bodyInitData !== undefined ? bodyInitData : headerInitData;
  if (typeof rawInitData !== "string" || !rawInitData.trim()) {
    return c.json(
      {
        success: false,
        code: "TELEGRAM_PROOF_REQUIRED",
        error: "Verified Telegram identity proof is required to start a student session.",
      },
      401
    );
  }

  const db = c.env.DB;
  const verifiedProof = await verifyAndConsumeTelegramStudentProof(db, rawInitData, c.env);
  if (!verifiedProof.valid) {
    return c.json(
      {
        success: false,
        code: verifiedProof.code === "PROOF_REQUIRED" ? "TELEGRAM_PROOF_REQUIRED" : verifiedProof.code,
        error: verifiedProof.reason,
      },
      verifiedProof.status
    );
  }

  // Optional claimed telegramUserId is never trusted; if sent, it MUST match verified proof exactly.
  const claimedRaw = body.telegramUserId !== undefined ? body.telegramUserId : body.telegram_user_id;
  const tgIdParsed = parseOptionalTelegramUserId(claimedRaw);
  if (!tgIdParsed.valid) {
    return c.json({ success: false, code: "INVALID_TELEGRAM_ID", error: tgIdParsed.error }, 400);
  }
  if (tgIdParsed.provided && tgIdParsed.value && tgIdParsed.value !== verifiedProof.telegramUserIdStr) {
    return c.json(
      {
        success: false,
        code: "IDENTITY_MISMATCH",
        error: "Claimed Telegram identity does not match the verified proof.",
      },
      403
    );
  }

  let displayName = verifiedProof.displayName || "Student";
  if (body.displayName !== undefined && body.displayName !== null) {
    if (typeof body.displayName !== "string") {
      return c.json({ success: false, error: "displayName must be a string" }, 400);
    }
    const trimmed = body.displayName.trim();
    if (trimmed.length > 100) {
      return c.json({ success: false, error: "displayName must be at most 100 characters" }, 400);
    }
    if (trimmed && !verifiedProof.displayName) {
      displayName = trimmed;
    }
  }

  const rawUsernameInput = body.username !== undefined ? body.username : body.telegramUsername;
  const tgUsernameParsed = parseOptionalTelegramUsername(
    verifiedProof.username || rawUsernameInput
  );
  if (!tgUsernameParsed.valid) {
    return c.json({ success: false, error: tgUsernameParsed.error }, 400);
  }
  const phoneParsed = parseOptionalSyncPhone(body.phone);
  if (!phoneParsed.valid) {
    return c.json({ success: false, error: phoneParsed.error }, 400);
  }
  const photoParsed = sanitizeStudentPhotoUrl(body.photoUrl);
  if (!photoParsed.valid) {
    return c.json({ success: false, error: photoParsed.error }, 400);
  }
  let categoryToPersist: string | null = null;
  if (body.category !== undefined && body.category !== null) {
    if (typeof body.category !== "string" || body.category.length > 100) {
      return c.json({ success: false, error: "category must be text of at most 100 characters" }, 400);
    }
    if (body.category.trim()) {
      categoryToPersist = normalizeCategory(body.category);
    }
  }
  let pwdToPersist: 0 | 1 | null | undefined = undefined;
  if (body.pwd !== undefined) {
    const pwdParsed = parseNullablePwdInput(body.pwd);
    if (!pwdParsed.valid) {
      return c.json({ success: false, error: pwdParsed.error }, 400);
    }
    pwdToPersist = pwdParsed.value;
  }
  let appVersionToPersist: string | null = null;
  if (body.appVersion !== undefined && body.appVersion !== null) {
    if (typeof body.appVersion !== "string" || body.appVersion.length > 48) {
      return c.json({ success: false, error: "appVersion must be text of at most 48 characters" }, 400);
    }
    appVersionToPersist = body.appVersion.trim();
  }

  // Authoritative server-verified identity ONLY.
  const verifiedTgId = verifiedProof.telegramUserIdStr;
  const uid = `tg:${verifiedTgId}`;

  // Fail closed on any database error while verifying account status.
  try {
    let disabledRow: { disabled?: number; suspension_reason?: string } | null = null;
    try {
      disabledRow = await db
        .prepare("SELECT disabled, COALESCE(suspension_reason, '') AS suspension_reason FROM users WHERE id = ?")
        .bind(uid)
        .first<{ disabled?: number; suspension_reason?: string }>();
    } catch (colErr: any) {
      if (!/no such column/i.test(String(colErr?.message || colErr || ""))) {
        throw colErr;
      }
      disabledRow = await db
        .prepare("SELECT disabled FROM users WHERE id = ?")
        .bind(uid)
        .first<{ disabled?: number }>();
    }
    if (disabledRow?.disabled === 1) {
      const reason = String(disabledRow.suspension_reason || "").trim();
      return c.json(
        {
          success: false,
          code: "ACCOUNT_DISABLED",
          error: reason
            ? `This account is suspended: ${reason}`
            : "This account is disabled. Contact an administrator.",
          ...(reason ? { suspensionReason: reason } : {}),
        },
        403
      );
    }
  } catch {
    return c.json(
      {
        success: false,
        code: "AUTH_UNAVAILABLE",
        error: "Unable to verify account status. Please retry.",
      },
      503
    );
  }

  // Upsert student user row strictly for the verified tg:<id> subject.
  const now = Date.now();
  try {
    await db
      .prepare(
        `INSERT INTO users (id, email, display_name, category, created_at, last_active)
         VALUES (?, '', ?, ?, ?, ?)
         ON CONFLICT(id) DO UPDATE SET
           display_name = CASE WHEN excluded.display_name != '' AND excluded.display_name != 'Student' THEN excluded.display_name ELSE users.display_name END,
           last_active = excluded.last_active`
      )
      .bind(uid, displayName, categoryToPersist || "Not set", now, now)
      .run();

    const cols = await getUsersProfileColumns(db);
    const setClauses: string[] = [];
    const bindValues: any[] = [];
    if (cols.hasTelegramUserId) {
      setClauses.push("telegram_user_id = ?");
      bindValues.push(verifiedTgId);
    }
    if (cols.hasTelegramUsername && tgUsernameParsed.provided && tgUsernameParsed.value) {
      setClauses.push("telegram_username = ?");
      bindValues.push(tgUsernameParsed.value);
    }
    if (cols.hasUsername && tgUsernameParsed.provided && tgUsernameParsed.value) {
      const collision = await db
        .prepare("SELECT id FROM users WHERE lower(username) = lower(?) AND id != ? LIMIT 1")
        .bind(tgUsernameParsed.value, uid)
        .first<{ id: string }>()
        .catch(() => null);
      if (!collision) {
        setClauses.push("username = COALESCE(NULLIF(username, ''), ?)");
        bindValues.push(tgUsernameParsed.value.toLowerCase());
      }
    }
    if (cols.hasPhone && phoneParsed.provided && phoneParsed.value) {
      setClauses.push("phone = ?");
      bindValues.push(phoneParsed.value);
      if (cols.hasPhoneDigits) {
        setClauses.push("phone_digits = ?");
        bindValues.push(normalizePhoneDigits(phoneParsed.value));
      }
    }
    if (cols.hasPhotoUrl && photoParsed.value) {
      setClauses.push("photo_url = ?");
      bindValues.push(photoParsed.value);
    }
    if (categoryToPersist) {
      setClauses.push("category = ?");
      bindValues.push(categoryToPersist);
    }
    if (cols.hasPwd && pwdToPersist !== undefined) {
      setClauses.push("pwd = ?");
      bindValues.push(pwdToPersist);
    }
    if (cols.hasAppVersion && appVersionToPersist) {
      setClauses.push("app_version = ?");
      bindValues.push(appVersionToPersist);
    }
    if (setClauses.length > 0) {
      bindValues.push(uid);
      await db.prepare(`UPDATE users SET ${setClauses.join(", ")} WHERE id = ?`).bind(...bindValues).run();
    }
    await getOrAssignEveId(db, uid, "", displayName).catch(() => {});
  } catch {
    return c.json(
      {
        success: false,
        code: "AUTH_UNAVAILABLE",
        error: "Unable to initialize student account. Please retry.",
      },
      503
    );
  }

  const signed = await signStudentSessionToken(
    {
      telegramUserId: verifiedTgId,
      displayName,
      proofAuthDate: verifiedProof.authDate,
    },
    c.env
  );

  return c.json({
    success: true,
    data: {
      token: signed.token,
      uid: signed.uid,
      telegramUserId: verifiedTgId,
      displayName,
      expiresAt: signed.expiresAt,
      expiresInSeconds: signed.expiresInSeconds,
    },
  });
});

// GET /api/auth/me - Current user auth info
authRoutes.get("/me", async (c) => {
  const user = c.get("user");
  const canBeAdmin =
    user?.tokenType !== "worker_student" &&
    user?.emailVerified === true &&
    Boolean(user?.email);
  return c.json({
    success: true,
    data: {
      ...user,
      isAdmin: canBeAdmin && Boolean(user?.isAdmin),
      isOwner: canBeAdmin && isOwnerEmail(user?.email, c.env),
    },
  });
});

export function validateUsername(name: string): { valid: boolean; error?: string } {
  const trimmed = name.trim();
  if (trimmed.length < 5) {
    return { valid: false, error: "A username must have at least 5 characters." };
  }
  if (trimmed.length > 32) {
    return { valid: false, error: "The username must not exceed 32 characters." };
  }
  if (/^[0-9]/.test(trimmed)) {
    return { valid: false, error: "Sorry, a username can't start with a number." };
  }
  if (trimmed.startsWith("_") || trimmed.endsWith("_")) {
    return { valid: false, error: "Sorry, this username is invalid." };
  }
  if (!/^[a-zA-Z0-9_]+$/.test(trimmed)) {
    return { valid: false, error: "Sorry, this username is invalid." };
  }
  return { valid: true };
}

export function deriveDefaultUsername(eveId: string): string {
  const cleaned = eveId.trim().toLowerCase().replace(/[^a-z0-9_]/g, "_");
  if (cleaned.length >= 5 && cleaned.length <= 32 && !/^[0-9_]/.test(cleaned) && !cleaned.endsWith("_")) {
    return cleaned;
  }
  return `ev_${cleaned.replace(/^[^a-z]+/, "")}`.slice(0, 32);
}

export async function getOrAssignUsername(
  db: D1Database,
  userId: string,
  eveId: string
): Promise<string> {
  const base = deriveDefaultUsername(eveId);
  let candidate = base;
  for (let attempt = 0; attempt < 10; attempt++) {
    if (attempt > 0) {
      candidate = `${base.slice(0, 28)}_${attempt}`;
    }
    try {
      const updateRes = await db
        .prepare("UPDATE users SET username = ? WHERE id = ? AND (username IS NULL OR username = '')")
        .bind(candidate, userId)
        .run();
      if (updateRes.meta?.changes && updateRes.meta.changes > 0) {
        return candidate;
      }
      const existing = await db
        .prepare("SELECT username FROM users WHERE id = ?")
        .bind(userId)
        .first<{ username: string | null }>();
      if (existing?.username) {
        return existing.username;
      }
    } catch (e: any) {
      if (String(e).includes("UNIQUE constraint failed") || String(e).includes("idx_users_username_lower")) {
        continue;
      }
      throw e;
    }
  }
  return base;
}

export function generateCandidateEveId(): string {
  const chars = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
  let code = "";
  for (let i = 0; i < 6; i++) {
    code += chars.charAt(Math.floor(Math.random() * chars.length));
  }
  return `EV-${code}`;
}

export async function getOrAssignEveId(
  db: D1Database,
  userId: string,
  initialEmail?: string,
  initialDisplayName?: string
): Promise<string> {
  const existing = await db
    .prepare("SELECT eve_id FROM users WHERE id = ?")
    .bind(userId)
    .first<{ eve_id: string | null }>();

  if (existing?.eve_id) {
    return existing.eve_id;
  }

  for (let attempt = 0; attempt < 10; attempt++) {
    const candidate = generateCandidateEveId();
    try {
      const updateRes = await db
        .prepare("UPDATE users SET eve_id = ? WHERE id = ? AND (eve_id IS NULL OR eve_id = '')")
        .bind(candidate, userId)
        .run();

      if (updateRes.meta?.changes && updateRes.meta.changes > 0) {
        return candidate;
      }

      // Check if user row was missing or set concurrently
      const check = await db
        .prepare("SELECT eve_id FROM users WHERE id = ?")
        .bind(userId)
        .first<{ eve_id: string | null }>();

      if (check?.eve_id) {
        return check.eve_id;
      }

      // User row does not exist yet: insert with candidate ID
      const now = Date.now();
      await db
        .prepare(
          `INSERT INTO users (id, email, display_name, created_at, last_active, eve_id)
           VALUES (?, ?, ?, ?, ?, ?)
           ON CONFLICT(id) DO UPDATE SET
             eve_id = CASE WHEN users.eve_id IS NULL OR users.eve_id = '' THEN excluded.eve_id ELSE users.eve_id END`
        )
        .bind(userId, initialEmail || "", initialDisplayName || "Student", now, now, candidate)
        .run();

      const recheck = await db
        .prepare("SELECT eve_id FROM users WHERE id = ?")
        .bind(userId)
        .first<{ eve_id: string | null }>();

      if (recheck?.eve_id) {
        return recheck.eve_id;
      }
    } catch (e: any) {
      if (String(e).includes("UNIQUE constraint failed") || String(e).includes("idx_users_eve_id")) {
        continue;
      }
      throw e;
    }
  }

  throw new Error("Failed to allocate unique EVE ID after multiple attempts");
}

// POST /api/users/sync - On login / foreground heartbeat
authRoutes.post("/sync", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "A profile object is required" }, 400);
  }
  if (body.displayName !== undefined && (typeof body.displayName !== "string" ||
      !body.displayName.trim() || body.displayName.length > 100)) {
    return c.json({ success: false, error: "Display name must contain 1-100 characters" }, 400);
  }
  const tgIdParsed = parseOptionalTelegramUserId(body.telegramUserId);
  if (!tgIdParsed.valid) {
    return c.json({ success: false, error: tgIdParsed.error }, 400);
  }
  for (const privField of ["uid", "userId", "expectedUid", "role", "isAdmin", "isOwner", "disabled", "premium", "isPremium", "emailVerified"]) {
    if (Object.hasOwn(body, privField)) {
      return c.json(
        {
          success: false,
          code: "FORBIDDEN_PROFILE_FIELD",
          error: `Field '${privField}' cannot be modified by profile sync.`,
        },
        403
      );
    }
  }
  // R3: Authoritative identity binding for telegram_user_id:
  // - worker_student: strictly pinned to JWT telegramUserId (cannot change or clear).
  // - firebase: cannot bind/reassign a new telegram_user_id without verified Telegram initData proof.
  let verifiedLinkTgId: string | null = null;
  if (user.tokenType === "worker_student") {
    const tokenTgId = String(user.telegramUserId || "").trim();
    if (!tokenTgId) {
      return c.json({ success: false, code: "AUTH_REQUIRED", error: "Missing verified Telegram identity." }, 401);
    }
    if (tgIdParsed.provided && tgIdParsed.value !== tokenTgId) {
      return c.json(
        {
          success: false,
          code: "IDENTITY_MISMATCH",
          error: "Cannot reassign Telegram identity on a student session.",
        },
        403
      );
    }
    verifiedLinkTgId = tokenTgId;
  } else if (tgIdParsed.provided && tgIdParsed.value) {
    const syncProofRaw = typeof body.telegramInitData === "string" ? body.telegramInitData.trim() : "";
    if (syncProofRaw) {
      const linkProof = await verifyAndConsumeTelegramStudentProof(c.env.DB, syncProofRaw, c.env);
      if (!linkProof.valid) {
        return c.json(
          { success: false, code: linkProof.code, error: linkProof.reason },
          linkProof.status
        );
      }
      if (linkProof.telegramUserIdStr !== tgIdParsed.value) {
        return c.json(
          {
            success: false,
            code: "IDENTITY_MISMATCH",
            error: "Claimed Telegram ID does not match verified proof.",
          },
          403
        );
      }
      const colsCheck = await getUsersProfileColumns(c.env.DB);
      if (colsCheck.hasTelegramUserId) {
        const conflict = await c.env.DB
          .prepare("SELECT id FROM users WHERE telegram_user_id = ? AND id != ? LIMIT 1")
          .bind(linkProof.telegramUserIdStr, user.uid)
          .first<{ id: string }>();
        if (conflict) {
          return c.json(
            {
              success: false,
              code: "TELEGRAM_ALREADY_LINKED",
              error: "This Telegram account is already linked to another user.",
            },
            409
          );
        }
      }
      verifiedLinkTgId = linkProof.telegramUserIdStr;
    } else {
      const colsCheck = await getUsersProfileColumns(c.env.DB);
      if (colsCheck.hasTelegramUserId) {
        const currentRow = await c.env.DB
          .prepare("SELECT telegram_user_id FROM users WHERE id = ? LIMIT 1")
          .bind(user.uid)
          .first<{ telegram_user_id?: string | null }>()
          .catch(() => null);
        const existingTgId = String(currentRow?.telegram_user_id || "").trim();
        if (existingTgId !== tgIdParsed.value) {
          return c.json(
            {
              success: false,
              code: "TELEGRAM_PROOF_REQUIRED",
              error: "Verified Telegram identity proof is required to link or change a Telegram account.",
            },
            403
          );
        }
        verifiedLinkTgId = existingTgId;
      }
    }
  }
  const rawSyncUsername = body.username !== undefined ? body.username : body.telegramUsername;
  const tgUsernameParsed = parseOptionalTelegramUsername(rawSyncUsername);
  if (!tgUsernameParsed.valid) {
    return c.json({ success: false, error: tgUsernameParsed.error }, 400);
  }
  const phoneParsed = parseOptionalSyncPhone(body.phone);
  if (!phoneParsed.valid) {
    return c.json({ success: false, error: phoneParsed.error }, 400);
  }
  const bioParsed = parseOptionalSyncBio(body.bio);
  if (!bioParsed.valid) {
    return c.json({ success: false, error: bioParsed.error }, 400);
  }
  const photoParsed = sanitizeStudentPhotoUrl(body.photoUrl);
  if (!photoParsed.valid) {
    return c.json({ success: false, error: photoParsed.error }, 400);
  }
  let categoryToPersist: string | null = null;
  if (body.category !== undefined && body.category !== null) {
    if (typeof body.category !== "string" || body.category.length > 100) {
      return c.json({ success: false, error: "category must be text of at most 100 characters" }, 400);
    }
    if (body.category.trim()) {
      categoryToPersist = normalizeCategory(body.category);
    }
  }
  let pwdToPersist: 0 | 1 | null | undefined = undefined;
  if (body.pwd !== undefined) {
    const pwdParsed = parseNullablePwdInput(body.pwd);
    if (!pwdParsed.valid) {
      return c.json({ success: false, error: pwdParsed.error }, 400);
    }
    pwdToPersist = pwdParsed.value;
  }
  let appVersionToPersist: string | null = null;
  if (body.appVersion !== undefined && body.appVersion !== null) {
    if (typeof body.appVersion !== "string" || body.appVersion.length > 48) {
      return c.json({ success: false, error: "appVersion must be text of at most 48 characters" }, 400);
    }
    appVersionToPersist = body.appVersion.trim();
  }
  const db = c.env.DB;
  const now = Date.now();

  const displayName = String(body.displayName || user.displayName || "Student").trim();
  // Identity comes from the verified token, never from editable profile input.
  const email = user.email.trim().toLowerCase();

  await db
    .prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active)
       VALUES (?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET
         email = excluded.email,
         display_name = CASE WHEN excluded.display_name != '' THEN excluded.display_name ELSE users.display_name END,
         last_active = excluded.last_active`
    )
    .bind(user.uid, email, displayName, now, now)
    .run();

  const eveId = await getOrAssignEveId(db, user.uid, email, displayName);

  const cols = await getUsersProfileColumns(db);
  const responseData: Record<string, any> = { eveId, displayName };
  if (
    cols.hasTelegramUserId ||
    cols.hasTelegramUsername ||
    cols.hasPhone ||
    cols.hasPhoneDigits ||
    cols.hasUsername ||
    cols.hasBio ||
    cols.hasPhotoUrl ||
    cols.hasPwd ||
    cols.hasAppVersion ||
    categoryToPersist !== null
  ) {
    const setClauses: string[] = [];
    const bindValues: any[] = [];
    if (cols.hasTelegramUserId && verifiedLinkTgId) {
      setClauses.push("telegram_user_id = ?");
      bindValues.push(verifiedLinkTgId);
    }
    if (cols.hasTelegramUsername && tgUsernameParsed.provided) {
      setClauses.push("telegram_username = ?");
      bindValues.push(tgUsernameParsed.value || null);
    }
    if (cols.hasUsername && tgUsernameParsed.provided) {
      if (!tgUsernameParsed.value) {
        if (body.username !== undefined) {
          setClauses.push("username = NULL");
        }
      } else {
        const collision = await db
          .prepare("SELECT id FROM users WHERE lower(username) = lower(?) AND id != ? LIMIT 1")
          .bind(tgUsernameParsed.value, user.uid)
          .first<{ id: string }>()
          .catch(() => null);
        if (!collision) {
          setClauses.push("username = ?");
          bindValues.push(tgUsernameParsed.value.toLowerCase());
        }
      }
    }
    if (cols.hasPhone && phoneParsed.provided) {
      setClauses.push("phone = ?");
      bindValues.push(phoneParsed.value || "");
      if (cols.hasPhoneDigits) {
        setClauses.push("phone_digits = ?");
        bindValues.push(normalizePhoneDigits(phoneParsed.value || ""));
      }
    }
    if (cols.hasBio && bioParsed.provided) {
      setClauses.push("bio = ?");
      bindValues.push(bioParsed.value);
    }
    if (cols.hasPhotoUrl && photoParsed.value) {
      setClauses.push("photo_url = ?");
      bindValues.push(photoParsed.value);
    }
    if (categoryToPersist) {
      setClauses.push("category = ?");
      bindValues.push(categoryToPersist);
    }
    if (cols.hasPwd && pwdToPersist !== undefined) {
      setClauses.push("pwd = ?");
      bindValues.push(pwdToPersist);
    }
    if (cols.hasAppVersion && appVersionToPersist) {
      setClauses.push("app_version = ?");
      bindValues.push(appVersionToPersist);
    }
    if (setClauses.length > 0) {
      bindValues.push(user.uid);
      await db
        .prepare(`UPDATE users SET ${setClauses.join(", ")} WHERE id = ?`)
        .bind(...bindValues)
        .run()
        .catch(() => {});
    }
    const selectCols = [
      "display_name",
      "category",
      cols.hasTelegramUserId ? "telegram_user_id" : "NULL AS telegram_user_id",
      cols.hasTelegramUsername ? "telegram_username" : "NULL AS telegram_username",
      cols.hasPhone ? "phone" : "NULL AS phone",
      cols.hasUsername ? "username" : "NULL AS username",
      cols.hasBio ? "bio" : "NULL AS bio",
      cols.hasPwd ? "pwd" : "NULL AS pwd",
      cols.hasPhotoUrl ? "photo_url" : "NULL AS photo_url",
      cols.hasAppVersion ? "app_version" : "NULL AS app_version",
    ].join(", ");
    const linkRow = await db
      .prepare(`SELECT ${selectCols} FROM users WHERE id = ?`)
      .bind(user.uid)
      .first<{
        display_name?: string | null;
        category?: string | null;
        telegram_user_id?: string | null;
        telegram_username?: string | null;
        phone?: string | null;
        username?: string | null;
        bio?: string | null;
        pwd?: number | null;
        photo_url?: string | null;
        app_version?: string | null;
      }>()
      .catch(() => null);
    if (linkRow?.display_name) {
      responseData.displayName = String(linkRow.display_name);
    }
    if (linkRow?.category) {
      responseData.category = normalizeCategory(linkRow.category);
    }
    if (linkRow?.telegram_user_id) {
      responseData.telegramUserId = String(linkRow.telegram_user_id);
    }
    if (linkRow?.telegram_username) {
      responseData.telegramUsername = String(linkRow.telegram_username);
    }
    if (cols.hasUsername) {
      const effectiveUsername = linkRow?.telegram_username || linkRow?.username || "";
      if (effectiveUsername) {
        responseData.username = String(effectiveUsername);
      }
    }
    if (cols.hasPhone && linkRow?.phone) {
      responseData.phone = String(linkRow.phone);
    }
    if (cols.hasBio && linkRow?.bio) {
      responseData.bio = String(linkRow.bio);
    }
    if (cols.hasPhotoUrl && linkRow?.photo_url) {
      responseData.photoUrl = String(linkRow.photo_url);
    }
    if (cols.hasPwd) {
      responseData.pwd = dbPwdToApi(linkRow?.pwd);
    }
    if (cols.hasAppVersion && linkRow?.app_version) {
      responseData.appVersion = String(linkRow.app_version);
    }
  }

  return c.json({ success: true, data: responseData });
});

// GET /api/users/username/check?u=... - Check username availability
authRoutes.get("/username/check", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const raw = String(c.req.query("u") || "").trim();
  const target = raw.startsWith("@") ? raw.substring(1).trim() : raw;

  const validation = validateUsername(target);
  if (!validation.valid) {
    return c.json({
      success: true,
      data: {
        available: false,
        code: "invalid",
        error: validation.error,
      },
    });
  }

  // Check if it belongs to current user
  const currentUserRow = await db
    .prepare("SELECT username FROM users WHERE id = ?")
    .bind(user.uid)
    .first<{ username: string | null }>()
    .catch(() => null);

  if (currentUserRow?.username && currentUserRow.username.toLowerCase() === target.toLowerCase()) {
    return c.json({
      success: true,
      data: {
        available: true,
        code: "current",
      },
    });
  }

  const existing = await db
    .prepare("SELECT id FROM users WHERE lower(username) = lower(?) AND id != ?")
    .bind(target, user.uid)
    .first<{ id: string }>()
    .catch(() => null);

  if (existing) {
    return c.json({
      success: true,
      data: {
        available: false,
        code: "taken",
        error: "Sorry, this username is already taken.",
      },
    });
  }

  return c.json({
    success: true,
    data: {
      available: true,
      code: "available",
    },
  });
});

// The app reports short-lived, authenticated foreground leases. No client
// timestamp or claimed user identity is trusted. Multiple devices are distinct.
const PRESENCE_TTL_MS = 180_000;
const PRESENCE_LAST_ACTIVE_THROTTLE_MS = 120_000;
const PRESENCE_CLEANUP_BATCH = 500;
const presenceSessionIdPattern =
  /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

export function isValidPresenceSessionId(value: unknown): value is string {
  return typeof value === "string" && presenceSessionIdPattern.test(value);
}

/**
 * Deletes a bounded batch of expired presence leases using `idx_presence_expiry`
 * while preserving all active and concurrently renewed leases.
 */
export async function pruneExpiredPresenceSessions(
  db: D1Database,
  nowMs: number = Date.now(),
  batchLimit: number = PRESENCE_CLEANUP_BATCH
): Promise<number> {
  const safeLimit = Math.max(1, Math.min(Math.floor(batchLimit || PRESENCE_CLEANUP_BATCH), 2000));
  try {
    const res = await db
      .prepare(
        `DELETE FROM user_presence_sessions
         WHERE expires_at <= ?
           AND (user_id, session_id) IN (
             SELECT user_id, session_id
             FROM user_presence_sessions
             WHERE expires_at <= ?
             LIMIT ?
           )`
      )
      .bind(nowMs, nowMs, safeLimit)
      .run();
    return Number(res?.meta?.changes ?? 0);
  } catch (err: any) {
    console.warn("Expired user_presence_sessions cleanup failed", { name: err?.name || "error" });
    return 0;
  }
}

// POST /api/users/presence - Claim one short authenticated foreground lease.
authRoutes.post("/presence", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body) ||
      !isValidPresenceSessionId(body.sessionId)) {
    return c.json({ success: false, error: "A valid sessionId is required" }, 400);
  }
  const now = Date.now();
  const nextExpiresAt = now + PRESENCE_TTL_MS;
  const db = c.env.DB;
  // Single D1 batch: safe for freshly authenticated users before /sync, throttles last_active
  // writes to once per 2 minutes (matching authMiddleware), and never shortens a newer valid lease.
  // Expired-session cleanup runs in scheduled maintenance rather than foreground heartbeats.
  await db.batch([
    db.prepare(
      `INSERT INTO users (id, email, display_name, created_at, last_active)
       VALUES (?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET last_active = excluded.last_active
       WHERE (excluded.last_active - COALESCE(users.last_active, 0)) > ?`
    ).bind(user.uid, user.email, user.displayName || "Student", now, now, PRESENCE_LAST_ACTIVE_THROTTLE_MS),
    db.prepare(
      `INSERT INTO user_presence_sessions (user_id, session_id, expires_at)
       VALUES (?, ?, ?)
       ON CONFLICT(user_id, session_id) DO UPDATE SET expires_at = excluded.expires_at
       WHERE excluded.expires_at > user_presence_sessions.expires_at`
    ).bind(user.uid, body.sessionId, nextExpiresAt),
  ]);
  return c.json({ success: true, data: { expiresAt: nextExpiresAt } });
});

// DELETE /api/users/presence - Revoke only this device session on background.
authRoutes.delete("/presence", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body) ||
      !isValidPresenceSessionId(body.sessionId)) {
    return c.json({ success: false, error: "A valid sessionId is required" }, 400);
  }
  await c.env.DB.prepare(
    "DELETE FROM user_presence_sessions WHERE user_id = ? AND session_id = ?"
  ).bind(user.uid, body.sessionId).run();
  return c.json({ success: true });
});

// GET /api/users/profile - Get profile data
authRoutes.get("/profile", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const cols = await getUsersProfileColumns(db);

  const selectCols = [
    "id",
    "eve_id",
    "email",
    "display_name",
    "dob",
    "category",
    cols.hasUsername ? "username" : "NULL AS username",
    cols.hasPhone ? "phone" : "NULL AS phone",
    cols.hasBio ? "bio" : "NULL AS bio",
    cols.hasPwd ? "pwd" : "NULL AS pwd",
    cols.hasPhotoUrl ? "photo_url" : "NULL AS photo_url",
    cols.hasAppVersion ? "app_version" : "NULL AS app_version",
    "created_at",
    "last_active",
  ].join(", ");

  const row = await db
    .prepare(`SELECT ${selectCols} FROM users WHERE id = ?`)
    .bind(user.uid)
    .first<UserRow>();

  // Only the authenticated owner sees their online lease; last_active is not
  // evidence of a currently connected device.
  const activeSession = await db.prepare(
    "SELECT 1 AS present FROM user_presence_sessions WHERE user_id = ? AND expires_at > ? LIMIT 1"
  ).bind(user.uid, Date.now()).first<{ present: number }>();
  const isOnline = Boolean(activeSession);

  let eveId = row?.eve_id;
  if (!eveId) {
    eveId = await getOrAssignEveId(db, user.uid, user.email, user.displayName);
  }

  let username = row?.username;
  if (!username && cols.hasUsername) {
    username = await getOrAssignUsername(db, user.uid, eveId);
  }
  username = username || "";

  if (!row) {
    return c.json({
      success: true,
      data: {
        id: user.uid,
        eveId: eveId,
        email: user.email,
        displayName: user.displayName,
        dob: "",
        category: "General",
        pwd: null,
        username: username,
        phone: "",
        bio: "",
        photoUrl: "",
        appVersion: "",
        isOnline,
      },
    });
  }

  return c.json({
    success: true,
    data: {
      id: row.id,
      eveId: eveId,
      email: row.email,
      displayName: row.display_name,
      dob: row.dob,
      category: normalizeCategory(row.category),
      pwd: dbPwdToApi(row.pwd),
      username: username,
      phone: row.phone || "",
      bio: row.bio || "",
      photoUrl: row.photo_url || "",
      appVersion: row.app_version || "",
      isOnline,
    },
  });
});

// PUT /api/users/profile - Android editors send one changed field at a time.
authRoutes.put("/profile", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "A profile object is required" }, 400);
  }
  for (const privField of [
    "id",
    "uid",
    "userId",
    "eveId",
    "eve_id",
    "email",
    "role",
    "isAdmin",
    "isOwner",
    "disabled",
    "premium",
    "isPremium",
    "emailVerified",
    "telegramUserId",
    "telegram_user_id",
  ]) {
    if (Object.hasOwn(body, privField)) {
      return c.json(
        {
          success: false,
          code: "FORBIDDEN_PROFILE_FIELD",
          error: `Field '${privField}' cannot be modified via profile update.`,
        },
        403
      );
    }
  }

  const cols = await getUsersProfileColumns(dbOrThrow(c.env.DB));
  const fields = {
    displayName: { column: "display_name", max: 100 },
    dob: { column: "dob", max: 32 },
    category: { column: "category", max: 100 },
    username: { column: "username", max: 33 },
    phone: { column: "phone", max: 32 },
    bio: { column: "bio", max: 160 },
    photoUrl: { column: "photo_url", max: 512 },
    appVersion: { column: "app_version", max: 48 },
  } as const;
  const supplied: Record<string, string> = {};
  const updatedColumns: string[] = [];
  for (const [field, rule] of Object.entries(fields)) {
    if (!Object.hasOwn(body, field)) continue;
    if (field === "photoUrl" && !cols.hasPhotoUrl) continue;
    if (field === "appVersion" && !cols.hasAppVersion) continue;
    if (body[field] === null && field === "photoUrl") {
      supplied[field] = "";
      updatedColumns.push(rule.column);
      continue;
    }
    if (typeof body[field] !== "string" || body[field].length > rule.max) {
      return c.json({ success: false, error: `${field} must be text of at most ${rule.max} characters` }, 400);
    }
    supplied[field] = body[field].trim();
    updatedColumns.push(rule.column);
  }

  let pwdParsed: { valid: true; value: 0 | 1 | null } | null = null;
  if (Object.hasOwn(body, "pwd")) {
    const parsedPwd = parseNullablePwdInput(body.pwd);
    if (!parsedPwd.valid) {
      return c.json({ success: false, error: parsedPwd.error }, 400);
    }
    pwdParsed = parsedPwd;
    if (cols.hasPwd) {
      updatedColumns.push("pwd");
    }
  }

  if (updatedColumns.length === 0) {
    return c.json({ success: false, error: "Provide at least one profile field to update" }, 400);
  }
  if (supplied.displayName === "") {
    return c.json({ success: false, error: "Display name cannot be empty" }, 400);
  }
  if (Object.hasOwn(supplied, "category")) {
    supplied.category = normalizeCategory(supplied.category);
  }
  if (Object.hasOwn(supplied, "photoUrl")) {
    const sanitized = sanitizeStudentPhotoUrl(supplied.photoUrl);
    if (!sanitized.valid) {
      return c.json({ success: false, error: sanitized.error }, 400);
    }
    supplied.photoUrl = sanitized.value;
  }
  if (supplied.username !== undefined) {
    const clean = supplied.username.replace(/^@/, "").trim();
    const validation = validateUsername(clean);
    if (!validation.valid) return c.json({ success: false, error: validation.error }, 400);
    supplied.username = clean.toLowerCase();
  }
  if (supplied.phone) {
    const digits = supplied.phone.replace(/[^0-9]/g, "");
    if (!/^\+?[0-9 -]+$/.test(supplied.phone) || digits.length < 7 || digits.length > 15) {
      return c.json({ success: false, error: "Please enter a valid phone number (7-15 digits)" }, 400);
    }
  }
  if (Object.hasOwn(supplied, "phone") && cols.hasPhoneDigits) {
    updatedColumns.push("phone_digits");
  }

  const now = Date.now();
  try {
    const insertCols = [
      "id",
      "email",
      "display_name",
      "dob",
      "category",
      "username",
      "phone",
      "bio",
      ...(cols.hasPhoneDigits ? ["phone_digits"] : []),
      ...(cols.hasPwd ? ["pwd"] : []),
      ...(cols.hasPhotoUrl ? ["photo_url"] : []),
      ...(cols.hasAppVersion ? ["app_version"] : []),
      "created_at",
      "last_active",
      "last_updated",
    ];
    const insertBinds: any[] = [
      user.uid,
      user.email,
      supplied.displayName ?? user.displayName ?? "Student",
      supplied.dob ?? "",
      supplied.category ?? "General",
      supplied.username ?? null,
      supplied.phone ?? "",
      supplied.bio ?? "",
      ...(cols.hasPhoneDigits ? [normalizePhoneDigits(supplied.phone ?? "")] : []),
      ...(cols.hasPwd ? [pwdParsed ? pwdParsed.value : null] : []),
      ...(cols.hasPhotoUrl ? [supplied.photoUrl ?? ""] : []),
      ...(cols.hasAppVersion ? [supplied.appVersion ?? ""] : []),
      now,
      now,
      now,
    ];
    const placeholders = insertCols.map(() => "?").join(", ");
    await c.env.DB.prepare(
      `INSERT INTO users (${insertCols.join(", ")})
       VALUES (${placeholders})
       ON CONFLICT(id) DO UPDATE SET
         ${updatedColumns.map((column) => `${column} = excluded.${column}`).join(", ")},
         last_updated = excluded.last_updated`
    ).bind(...insertBinds).run();
  } catch (e: any) {
    if (String(e).includes("UNIQUE constraint failed") || String(e).includes("idx_users_username_lower")) {
      return c.json({ success: false, error: "Sorry, this username is already taken." }, 409);
    }
    throw e;
  }
  return c.json({
    success: true,
    data: {
      ...(Object.hasOwn(supplied, "category") ? { category: supplied.category } : {}),
      ...(pwdParsed ? { pwd: dbPwdToApi(pwdParsed.value) } : {}),
      ...(Object.hasOwn(supplied, "photoUrl") ? { photoUrl: supplied.photoUrl } : {}),
    },
  });
});

function dbOrThrow(db: D1Database): D1Database {
  return db;
}

function detectStrictStudentAvatar(
  bytes: Uint8Array,
  declaredMime?: string
): { mime: string; ext: "jpg" | "png" | "webp" } | null {
  if (!bytes || bytes.length < 12 || bytes.length > 1024 * 1024) {
    return null;
  }
  let detected: { mime: string; ext: "jpg" | "png" | "webp" } | null = null;
  if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    detected = { mime: "image/jpeg", ext: "jpg" };
  } else if (
    bytes[0] === 0x89 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x4e &&
    bytes[3] === 0x47 &&
    bytes[4] === 0x0d &&
    bytes[5] === 0x0a &&
    bytes[6] === 0x1a &&
    bytes[7] === 0x0a
  ) {
    detected = { mime: "image/png", ext: "png" };
  } else if (
    bytes[0] === 0x52 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x46 &&
    bytes[8] === 0x57 &&
    bytes[9] === 0x45 &&
    bytes[10] === 0x42 &&
    bytes[11] === 0x50
  ) {
    detected = { mime: "image/webp", ext: "webp" };
  }
  if (!detected) return null;
  const cleanDeclared = String(declaredMime || "").split(";")[0].trim().toLowerCase();
  if (cleanDeclared) {
    const allowedMatch =
      (detected.ext === "jpg" && (cleanDeclared === "image/jpeg" || cleanDeclared === "image/jpg")) ||
      cleanDeclared === detected.mime;
    if (!allowedMatch) return null;
  }
  return detected;
}

// POST /api/users/avatar - Upload student profile picture (<= 1 MB, JPEG/PNG/WebP magic bytes + MIME)
authRoutes.post("/avatar", async (c) => {
  const user = c.get("user");
  const parsedPayload = await parseAvatarUploadPayload(c);
  if (parsedPayload.error || !parsedPayload.imageBytes) {
    return c.json({ success: false, error: parsedPayload.error || "Image payload required" }, 400);
  }
  if (parsedPayload.imageBytes.byteLength > 1024 * 1024) {
    return c.json({ success: false, error: "Profile image exceeds 1 MB limit" }, 400);
  }
  const detected = detectStrictStudentAvatar(parsedPayload.imageBytes, parsedPayload.declaredMime);
  if (!detected) {
    return c.json({ success: false, error: "Supported profile photo formats: JPEG, PNG, WebP (max 1 MB)" }, 400);
  }

  const db = c.env.DB;
  const cols = await getUsersProfileColumns(db);
  if (!cols.hasPhotoUrl) {
    return c.json({ success: false, error: "User avatar storage migration missing" }, 503);
  }

  const prevRow = await db
    .prepare("SELECT photo_url FROM users WHERE id = ?")
    .bind(user.uid)
    .first<{ photo_url?: string }>()
    .catch(() => null);
  const oldKey = extractStorageAvatarKey(String(prevRow?.photo_url || ""), "user-avatars/");

  const safeUid = user.uid.replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64) || "user";
  const storage = new AssetStorage(c.env);
  const storagePath = `user-avatars/${safeUid}/${crypto.randomUUID()}.${detected.ext}`;
  const storedLoc = await storage.uploadFile(storagePath, parsedPayload.imageBytes, detected.mime);
  const photoUrl = buildAvatarProxyUrl(
    `/api/users/${encodeURIComponent(user.uid)}/avatar`,
    storagePath,
    storedLoc
  );
  const now = Date.now();
  await db
    .prepare(
      `INSERT INTO users (id, email, display_name, photo_url, created_at, last_active, last_updated)
       VALUES (?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET photo_url = excluded.photo_url, last_updated = excluded.last_updated`
    )
    .bind(user.uid, user.email.trim().toLowerCase(), user.displayName || "Student", photoUrl, now, now, now)
    .run();

  if (oldKey && oldKey !== storagePath) {
    try {
      await storage.deleteFiles([oldKey]);
    } catch {}
  }

  return c.json({ success: true, data: { photoUrl } });
});

// GET /api/users/:id/avatar - Public Worker media proxy for user DP (never exposes Bot tokens)
authRoutes.get("/:id/avatar", async (c) => {
  const targetId = decodeURIComponent(String(c.req.param("id") || "").trim());
  if (!targetId) {
    return c.json({ success: false, error: "User ID required" }, 400);
  }
  const db = c.env.DB;
  const row = await db
    .prepare("SELECT photo_url FROM users WHERE id = ?")
    .bind(targetId)
    .first<{ photo_url?: string }>()
    .catch(() => null);
  const storedUrl = String(row?.photo_url || "").trim();
  const storageKey = extractStorageAvatarKey(storedUrl, "user-avatars/");
  if (!storageKey) {
    return c.json({ success: false, error: "Avatar not found" }, 404);
  }
  return serveCachedStorageMedia(c, storageKey, {
    notFoundMessage: "Avatar unavailable",
    fallbackContentType: "image/jpeg",
  });
});

// GET /api/users/notifications - Per-student in-app notifications inbox
authRoutes.get("/notifications", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const limitRaw = parseInt(c.req.query("limit") || "50", 10);
  const limit = Math.max(1, Math.min(Number.isFinite(limitRaw) ? limitRaw : 50, 100));
  try {
    const [{ results }, unreadRow] = await Promise.all([
      db
        .prepare(
          `SELECT id, title, message, type, batch_id, metadata_json, is_read, read_at, created_at
           FROM student_notifications
           WHERE user_id = ?
           ORDER BY created_at DESC
           LIMIT ?`
        )
        .bind(user.uid, limit)
        .all<any>(),
      db
        .prepare("SELECT COUNT(*) AS cnt FROM student_notifications WHERE user_id = ? AND is_read = 0")
        .bind(user.uid)
        .first<{ cnt: number }>(),
    ]);
    const data = (results || []).map((r) => ({
      id: r.id,
      title: r.title || "",
      message: r.message || "",
      type: r.type || "system",
      batchId: r.batch_id || null,
      isRead: Boolean(r.is_read),
      readAt: r.read_at || null,
      createdAt: Number(r.created_at || 0),
    }));
    return c.json({ success: true, data, unreadCount: Number(unreadRow?.cnt || 0) });
  } catch {
    return c.json({ success: true, data: [], unreadCount: 0 });
  }
});

// POST /api/users/notifications/read - Mark per-student notifications read
authRoutes.post("/notifications/read", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const db = c.env.DB;
  const now = Date.now();
  try {
    if (body?.markAll) {
      await db
        .prepare("UPDATE student_notifications SET is_read = 1, read_at = ? WHERE user_id = ? AND is_read = 0")
        .bind(now, user.uid)
        .run();
      return c.json({ success: true });
    }
    const ids = Array.isArray(body?.ids)
      ? Array.from(new Set(body.ids.map((id: any) => String(id || "").trim()).filter(Boolean))).slice(0, 50)
      : [];
    if (ids.length === 0) {
      return c.json({ success: false, error: "Provide notification ids or markAll=true" }, 400);
    }
    const placeholders = ids.map(() => "?").join(", ");
    await db
      .prepare(`UPDATE student_notifications SET is_read = 1, read_at = ? WHERE user_id = ? AND id IN (${placeholders})`)
      .bind(now, user.uid, ...ids)
      .run();
    return c.json({ success: true });
  } catch {
    return c.json({ success: true });
  }
});

// POST /api/users/fcm-token - Save FCM token & clear previous delivery error diagnostics
authRoutes.post("/fcm-token", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const token = String(body.fcmToken || "").trim();
  const db = c.env.DB;
  const now = Date.now();

  if (!token) {
    return c.json({ success: false, error: "Token cannot be empty" }, 400);
  }

  const cols = await getUsersProfileColumns(db);
  if (cols.hasFcmTokenMeta) {
    await db
      .prepare(
        `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token, fcm_token_updated_at, fcm_token_invalid, fcm_last_error)
         VALUES (?, ?, ?, ?, ?, ?, ?, 0, '')
         ON CONFLICT(id) DO UPDATE SET
           fcm_token = excluded.fcm_token,
           fcm_token_updated_at = excluded.fcm_token_updated_at,
           fcm_token_invalid = 0,
           fcm_last_error = ''`
      )
      .bind(user.uid, user.email, user.displayName, now, now, token, now)
      .run();
  } else {
    await db
      .prepare(
        `INSERT INTO users (id, email, display_name, created_at, last_active, fcm_token)
         VALUES (?, ?, ?, ?, ?, ?)
         ON CONFLICT(id) DO UPDATE SET fcm_token = excluded.fcm_token`
      )
      .bind(user.uid, user.email, user.displayName, now, now, token)
      .run();
  }

  return c.json({ success: true });
});

// DELETE /api/users/account - User Account Deletion (GDPR/Privacy)
authRoutes.delete("/account", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const uid = user.uid;

  // Batch delete user records across all tables
  await db.batch([
    db.prepare("DELETE FROM pinned_exams WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM bookmarks WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM attempt_answers WHERE attempt_id IN (SELECT id FROM attempts WHERE user_id = ?)").bind(uid),
    db.prepare("DELETE FROM attempts WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM attempt_locks WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM leaderboard WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM overall_leaderboard WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM feedback_messages WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM feedback_post_replies WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM poll_votes WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM attempt_sessions WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM tutor_assistance_records WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM user_presence_sessions WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM user_bonus_attempts WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM student_notifications WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM admin_analytics_exam_users WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM premium_entitlement_grants WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM premium_entitlements WHERE user_id = ?").bind(uid),
    db.prepare("DELETE FROM rate_limits WHERE key IN (?, ?, ?, ?)").bind(
      `uid:${uid}`,
      `uid:${uid}:general`,
      `uid:${uid}:submit`,
      `uid:${uid}:start`
    ),
    // Financial premium_orders and immutable audit records are intentionally retained.
    db.prepare("DELETE FROM users WHERE id = ?").bind(uid),
  ]);

  return c.json({ success: true, message: "Account and associated data deleted successfully." });
});
