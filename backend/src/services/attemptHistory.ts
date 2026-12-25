// ============================================================================
// Bounded Attempt History Pagination & Keyset Continuation Helpers
// Backward-compatible: omits pagination only when legacy callers don't ask,
// while supporting deterministic (timestamp DESC, id DESC) cursors and
// summary-vs-detail retrieval.
// ============================================================================

export const DEFAULT_HISTORY_PAGE_LIMIT = 25;
export const MAX_HISTORY_PAGE_LIMIT = 100;

export interface AttemptCursor {
  timestamp: number;
  id: string;
}

export function clampHistoryLimit(raw: string | undefined | null, fallback: number = DEFAULT_HISTORY_PAGE_LIMIT): number {
  if (!raw) return fallback;
  const parsed = Number.parseInt(String(raw).trim(), 10);
  if (!Number.isFinite(parsed) || parsed <= 0) return fallback;
  return Math.min(parsed, MAX_HISTORY_PAGE_LIMIT);
}

/**
 * Encodes a stable keyset cursor for (timestamp DESC, id DESC) pagination.
 */
export function encodeAttemptCursor(timestamp: number, id: string): string {
  const cleanTs = Math.floor(Number(timestamp || 0));
  const cleanId = String(id || '').trim();
  if (!Number.isFinite(cleanTs) || cleanTs < 0 || !cleanId) return '';
  return `${cleanTs}:${cleanId}`;
}

/**
 * Decodes and strictly validates a keyset cursor. Returns null on malformed/stale input.
 */
export function decodeAttemptCursor(raw: string | undefined | null): AttemptCursor | null {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.length > 160) return null;
  const sep = trimmed.indexOf(':');
  if (sep <= 0 || sep >= trimmed.length - 1) return null;
  const tsPart = trimmed.slice(0, sep);
  const idPart = trimmed.slice(sep + 1);
  if (!/^\d{1,16}$/.test(tsPart) || !idPart || /\s/.test(idPart)) return null;
  const timestamp = Number(tsPart);
  if (!Number.isSafeInteger(timestamp) || timestamp < 0) return null;
  return { timestamp, id: idPart };
}
