// ============================================================================
// Public Student Telegram Mini App Authentication Landing Page
// Mounted at GET /student-auth (outside /api/* so it is reachable pre-auth).
// Strictly static & read-only: exposes zero secrets, zero admin tools, zero
// JWTs, and never reads, logs, stores, or transmits WebApp initData.
// ============================================================================

import { Context, Hono } from "hono";
import { Env } from "../types";

export const STUDENT_AUTH_CSP =
  "default-src 'none'; script-src 'unsafe-inline' https://telegram.org; style-src 'unsafe-inline'; img-src 'none'; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-ancestors https://web.telegram.org https://*.telegram.org;";

export function renderStudentAuthHtml(): string {
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
  <meta name="referrer" content="no-referrer" />
  <meta name="robots" content="noindex,nofollow" />
  <title>EVE Student Verification</title>
  <script src="https://telegram.org/js/telegram-web-app.js"></script>
  <style>
    :root {
      color-scheme: light dark;
      --bg: var(--tg-theme-bg-color, #ffffff);
      --surface: var(--tg-theme-secondary-bg-color, #f4f5f7);
      --text: var(--tg-theme-text-color, #141b29);
      --muted: var(--tg-theme-hint-color, #667085);
      --accent: var(--tg-theme-button-color, #2481cc);
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 24px;
      background: var(--bg);
      color: var(--text);
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    }
    .card {
      width: 100%;
      max-width: 420px;
      padding: 28px 24px;
      border-radius: 16px;
      background: var(--surface);
      text-align: center;
    }
    .badge {
      display: inline-block;
      margin-bottom: 12px;
      padding: 4px 10px;
      border-radius: 999px;
      font-size: 12px;
      font-weight: 600;
      color: #fff;
      background: var(--accent);
    }
    h1 {
      margin: 0 0 10px;
      font-size: 20px;
      line-height: 1.3;
    }
    p {
      margin: 0;
      font-size: 14px;
      line-height: 1.5;
      color: var(--muted);
    }
  </style>
</head>
<body>
  <main class="card" role="main" aria-live="polite">
    <span class="badge">EVE</span>
    <h1 id="title">Student Verification</h1>
    <p id="status">Open this page from the EVE app inside Telegram to continue student account verification.</p>
  </main>
  <script>
    (function () {
      var titleEl = document.getElementById("title");
      var statusEl = document.getElementById("status");
      var tg = window.Telegram && window.Telegram.WebApp;
      if (!tg) {
        return;
      }
      try {
        tg.ready();
      } catch (_e) {}
      var hasSignedPayload = typeof tg.initData === "string" && tg.initData.length > 0;
      if (hasSignedPayload) {
        if (titleEl) {
          titleEl.textContent = "Verification Ready";
        }
        if (statusEl) {
          statusEl.textContent = "Telegram Mini App context is ready. Verification is completed only inside the EVE app after server-side checks. You may return to the EVE app.";
        }
      } else if (statusEl) {
        statusEl.textContent = "Signed Telegram verification data is not present in this session. Launch verification from the EVE app inside Telegram.";
      }
    })();
  </script>
</body>
</html>`;
}

export const studentAuthPage = new Hono<{ Bindings: Env }>();

export function handleStudentAuthPage(c: Context) {
  c.header("Content-Type", "text/html; charset=utf-8");
  c.header("Cache-Control", "no-store, no-cache, must-revalidate");
  c.header("Pragma", "no-cache");
  c.header("X-Content-Type-Options", "nosniff");
  c.header("Referrer-Policy", "no-referrer");
  c.header("Content-Security-Policy", STUDENT_AUTH_CSP);
  return c.html(renderStudentAuthHtml());
}

studentAuthPage.get("/", handleStudentAuthPage);
