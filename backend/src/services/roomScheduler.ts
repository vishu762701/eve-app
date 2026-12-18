// ============================================================================
// Pure Non-AI Room Scheduled Message Promotion Helper
// ============================================================================

import { Env } from "../types";
import { readAppConfig } from "../util/appConfig";
import { dispatchRoomMessagePush } from "../util/fcmPush";

/**
 * Promotes due scheduled room messages (`status = 'scheduled'`) to `'sent'`
 * and dispatches non-silent FCM push notifications.
 */
export async function promoteDueScheduledRoomMessages(
  env: Env,
  now: number = Date.now(),
  ctx?: Pick<ExecutionContext, "waitUntil">
): Promise<number> {
  const db = env.DB;
  try {
    const tableExists = await db
      .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'eve_room_messages' LIMIT 1")
      .first();
    if (!tableExists) return 0;

    const { results: dueRows } = await db
      .prepare(
        `SELECT m.id, m.room_id, m.text, m.media_type, m.poll_json, m.is_silent, m.scheduled_at,
                COALESCE(m.target_category, 'All Users') AS target_category,
                COALESCE(m.target_exam_id, '') AS target_exam_id,
                r.title as room_title
         FROM eve_room_messages m
         LEFT JOIN eve_rooms r ON r.id = m.room_id
         WHERE m.status = 'scheduled' AND m.scheduled_at > 0 AND m.scheduled_at <= ?
         ORDER BY m.scheduled_at ASC, m.id ASC
         LIMIT 100`
      )
      .bind(now)
      .all<{
        id: number;
        room_id: string;
        text: string;
        media_type: string;
        poll_json: string;
        is_silent: number;
        scheduled_at: number;
        target_category?: string;
        target_exam_id?: string;
        room_title?: string;
      }>();

    const rows = dueRows || [];
    if (rows.length === 0) return 0;

    let promoted = 0;
    const cfg = await readAppConfig(db).catch(() => null);
    for (const row of rows) {
      const effectiveAt = Number(row.scheduled_at || 0) > 0 ? Number(row.scheduled_at) : now;
      const batchRes = await db.batch([
        db
          .prepare(
            "UPDATE eve_room_messages SET status = 'sent', created_at = ? WHERE id = ? AND status = 'scheduled'"
          )
          .bind(effectiveAt, row.id),
        db
          .prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = ?")
          .bind(now, row.room_id),
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT ?, 'message_created', ?, ?, ? WHERE EXISTS (SELECT 1 FROM eve_room_messages WHERE id = ? AND status = 'sent')"
          )
          .bind(
            row.room_id,
            row.id,
            JSON.stringify({ mediaType: row.media_type || "", isSilent: Boolean(row.is_silent), promotedFromScheduled: true }),
            now,
            row.id
          ),
      ]);
      if ((batchRes[0]?.meta?.changes ?? 0) === 1) {
        promoted++;
        if (!row.is_silent) {
          let previewText = String(row.text || "").trim();
          if (!previewText && row.poll_json) {
            try {
              previewText = String(JSON.parse(row.poll_json)?.question || "").trim();
            } catch {}
          }
          const roomTitle =
            row.room_id === "announcements" && cfg?.announcementChannelName
              ? cfg.announcementChannelName
              : String(row.room_title || "Announcements");
          const pushPromise = dispatchRoomMessagePush(env, {
            roomId: row.room_id,
            roomTitle,
            msgId: Number(row.id),
            previewText,
            mediaType: row.media_type || "",
            isSilent: false,
            targetCategory: row.target_category || "All Users",
            targetExamId: row.target_exam_id || "",
          }).catch(() => {});
          if (ctx && typeof ctx.waitUntil === "function") {
            ctx.waitUntil(pushPromise);
          } else {
            await pushPromise;
          }
        }
      }
    }
    return promoted;
  } catch (err: any) {
    console.error("[RoomScheduler] Room scheduled message promotion failed:", err?.message || err);
    return 0;
  }
}
