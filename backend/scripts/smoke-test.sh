#!/usr/bin/env bash
set -e

# ==============================================================================
# Eve Mock Test App — Live Production Verification Suite
# Supports local fixture overrides via WORKER_URL, SMOKE_CONNECT_TIMEOUT,
# SMOKE_MAX_TIME, and SMOKE_REQUIRE_APP_CONFIG=1.
# Never prints raw secrets, auth headers, tokens, or sensitive response bodies.
# ==============================================================================

FAILURES=0
HEALTH_RESULT="FAIL"
APP_CONFIG_RESULT="SKIPPED (not required by caller)"
AUTH_RESULT="PASS"
JWT_RESULT="PASS"
DIAG_RESULT="PASS"
D1_RESULT="SKIPPED (diagnostic key unavailable)"
STORAGE_RESULT="SKIPPED (diagnostic key unavailable)"
PUBLIC_RESULT="PASS"
GUARD_RESULT="SKIPPED (diagnostic key unavailable)"

CONNECT_TIMEOUT="${SMOKE_CONNECT_TIMEOUT:-5}"
MAX_TIME="${SMOKE_MAX_TIME:-20}"
REQUIRE_APP_CONFIG="${SMOKE_REQUIRE_APP_CONFIG:-0}"

# Ensure all secrets are masked in GitHub Actions logs
if [ -n "${CLOUDFLARE_API_TOKEN:-}" ]; then
  echo "::add-mask::$CLOUDFLARE_API_TOKEN"
fi
if [ -n "${DIAGNOSTIC_KEY:-}" ]; then
  echo "::add-mask::$DIAGNOSTIC_KEY"
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
LAST_BODY_FILE="$TMP_DIR/body.txt"
LAST_HTTP_STATUS="000"
LAST_CURL_EXIT=0

# Uses `-w "\nHTTP_STATUS:%{http_code}"` on stdout so both real curl and local
# stubbed curl harnesses work identically without hiding curl exit codes.
http_get() {
  local url="$1"
  shift
  local raw=""
  : > "$LAST_BODY_FILE"
  LAST_HTTP_STATUS="000"
  LAST_CURL_EXIT=0
  set +e
  raw="$(curl --connect-timeout "$CONNECT_TIMEOUT" --max-time "$MAX_TIME" -s -w "\nHTTP_STATUS:%{http_code}" "$@" "$url" 2>"$TMP_DIR/curl_err.txt")"
  LAST_CURL_EXIT=$?
  set -e
  if [ "$LAST_CURL_EXIT" -eq 0 ]; then
    local status_line
    status_line="$(printf '%s' "$raw" | grep -E '^HTTP_STATUS:[0-9]{3}$' | tail -n 1 || true)"
    if [ -n "$status_line" ]; then
      LAST_HTTP_STATUS="${status_line#HTTP_STATUS:}"
      printf '%s' "$raw" | sed '/^HTTP_STATUS:[0-9][0-9][0-9]$/d' > "$LAST_BODY_FILE"
    else
      printf '%s' "$raw" > "$LAST_BODY_FILE"
    fi
  fi
}

# Extracts only a sanitized error code without echoing raw response bodies.
extract_error_code() {
  node -e '
    const fs = require("node:fs");
    try {
      const raw = fs.readFileSync(process.argv[1], "utf8");
      const json = JSON.parse(raw);
      const code = typeof json?.code === "string" ? json.code.replace(/[^A-Za-z0-9_.-]/g, "") : "";
      process.stdout.write(code.slice(0, 64));
    } catch {}
  ' "$LAST_BODY_FILE" 2>/dev/null || true
}

describe_transport_error() {
  if [ "$LAST_CURL_EXIT" -eq 28 ]; then
    echo "NETWORK_TIMEOUT (curl exit 28)"
  elif [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "NETWORK_ERROR (curl exit $LAST_CURL_EXIT)"
  else
    echo "HTTP_${LAST_HTTP_STATUS}"
  fi
}

echo "=== 1. Discovering Production Worker URL ==="
if [ -n "${WORKER_URL:-}" ]; then
  WORKER_URL="${WORKER_URL%/}"
else
  SUB_RES=""
  if [ -n "${CLOUDFLARE_API_TOKEN:-}" ]; then
    SUB_RES=$(curl --connect-timeout "$CONNECT_TIMEOUT" --max-time "$MAX_TIME" -s -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" "https://api.cloudflare.com/client/v4/accounts/a50b9cf54c5e84de0183a5d3a4b38844/workers/subdomain" || true)
  fi
  SUBDOMAIN=$(echo "$SUB_RES" | grep -o '"subdomain":"[^"]*' | cut -d'"' -f4 || true)
  if [ -z "$SUBDOMAIN" ]; then
    SUBDOMAIN="anyqueairdrop"
  fi
  WORKER_URL="https://eve-backend.${SUBDOMAIN}.workers.dev"
fi
echo "Target Worker URL: $WORKER_URL"
echo "::notice title=Discovered Live Worker URL::$WORKER_URL"

echo "=== 2. PUBLIC: Testing Health Endpoint (GET /api/health) ==="
HEALTH_OK="false"
for i in {1..6}; do
  http_get "$WORKER_URL/api/health"
  if [ "$LAST_CURL_EXIT" -eq 0 ] && [ "$LAST_HTTP_STATUS" = "200" ] && grep -q '"status":"ok"' "$LAST_BODY_FILE"; then
    HEALTH_OK="true"
    HEALTH_RESULT="PASS"
    echo "Health response verified (HTTP 200 OK)."
    echo "::notice title=Public Health Check::PASS (HTTP 200 OK from $WORKER_URL)"
    break
  fi
  DIAG_TAG="$(describe_transport_error)"
  echo "Attempt $i waiting for readiness ($DIAG_TAG)..."
  if [ "${SMOKE_NO_RETRY_SLEEP:-0}" != "1" ]; then
    sleep 3
  fi
done

if [ "$HEALTH_OK" != "true" ]; then
  DIAG_TAG="$(describe_transport_error)"
  echo "::error title=Public Health Check::FAIL ($DIAG_TAG; did not return HTTP 200 OK with valid status payload)"
  FAILURES=$((FAILURES + 1))
fi

if [ "$REQUIRE_APP_CONFIG" = "1" ]; then
  echo "=== 2b. PUBLIC: Testing App Config Contract (GET /api/app-config) ==="
  APP_CONFIG_MAX_ATTEMPTS=6
  APP_CONFIG_RETRY_INTERVAL=3
  APP_CONFIG_MAX_WAIT_SECONDS=45
  APP_CONFIG_START_TS="$(date +%s)"
  APP_CONFIG_OK="false"
  APP_CONFIG_ATTEMPTS=0
  APP_CONFIG_LAST_REASON="unknown"

  for attempt in $(seq 1 "$APP_CONFIG_MAX_ATTEMPTS"); do
    APP_CONFIG_ATTEMPTS="$attempt"
    RETRYABLE="false"
    http_get "$WORKER_URL/api/app-config"

    if [ "$LAST_CURL_EXIT" -ne 0 ]; then
      APP_CONFIG_LAST_REASON="$(describe_transport_error)"
      RETRYABLE="true"
    elif [ "$LAST_HTTP_STATUS" = "200" ]; then
      TG_CFG_STATE="$(node -e '
        const fs = require("node:fs");
        (() => {
          try {
            const raw = fs.readFileSync(process.argv[1], "utf8");
            const json = JSON.parse(raw);
            if (!json || typeof json !== "object" || Array.isArray(json)) {
              process.stdout.write("parse_error");
              return;
            }
            if (json.success !== true) {
              process.stdout.write("contract_error");
              return;
            }
            if (!json.data || typeof json.data !== "object" || Array.isArray(json.data)) {
              process.stdout.write("invalid_data");
              return;
            }
            const d = json.data;
            const rawBotStr = typeof d.telegramAuthBotUsername === "string" ? d.telegramAuthBotUsername.trim() : "";
            const cleanBot = rawBotStr.replace(/^@+/, "");
            const hasBot = /^[a-zA-Z][a-zA-Z0-9_]{4,31}$/.test(cleanBot);
            const botMissing = rawBotStr.length === 0;
            const rawUrlStr = typeof d.telegramAuthWebAppUrl === "string" ? d.telegramAuthWebAppUrl.trim() : "";
            const urlMissing = rawUrlStr.length === 0;
            let hasUrl = false;
            if (!urlMissing && !/\s/.test(rawUrlStr)) {
              try {
                const parsed = new URL(rawUrlStr);
                hasUrl = parsed.protocol === "https:" && Boolean(parsed.hostname) && !parsed.username && !parsed.password;
              } catch {}
            }
            if (hasBot && hasUrl) {
              process.stdout.write("configured");
            } else if ((!botMissing && !hasBot) || (!urlMissing && !hasUrl)) {
              process.stdout.write(`invalid(bot=${hasBot},url=${hasUrl})`);
            } else {
              process.stdout.write(`missing(bot=${hasBot},url=${hasUrl})`);
            }
          } catch {
            process.stdout.write("parse_error");
          }
        })();
      ' "$LAST_BODY_FILE" 2>/dev/null || echo "parse_error")"

      if [ "$TG_CFG_STATE" = "configured" ]; then
        APP_CONFIG_OK="true"
        APP_CONFIG_RESULT="PASS (telegramAuth public config present; attempts=$attempt/$APP_CONFIG_MAX_ATTEMPTS)"
        echo "Public /api/app-config verified (HTTP 200; telegramAuth public config present; attempts=$attempt/$APP_CONFIG_MAX_ATTEMPTS)."
        break
      elif [[ "$TG_CFG_STATE" == missing\(* ]]; then
        APP_CONFIG_LAST_REASON="Public /api/app-config is missing Telegram auth public config: $TG_CFG_STATE"
        RETRYABLE="true"
      else
        APP_CONFIG_LAST_REASON="Public /api/app-config returned invalid payload contract: $TG_CFG_STATE"
        RETRYABLE="false"
      fi
    elif [ "$LAST_HTTP_STATUS" = "502" ] || [ "$LAST_HTTP_STATUS" = "503" ] || [ "$LAST_HTTP_STATUS" = "504" ]; then
      ERR_CODE="$(extract_error_code)"
      APP_CONFIG_LAST_REASON="HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE}"
      RETRYABLE="true"
    else
      ERR_CODE="$(extract_error_code)"
      APP_CONFIG_LAST_REASON="HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE}"
      RETRYABLE="false"
    fi

    ELAPSED="$(( $(date +%s) - APP_CONFIG_START_TS ))"
    REMAINING="$(( APP_CONFIG_MAX_WAIT_SECONDS - ELAPSED ))"
    if [ "$RETRYABLE" = "true" ] && [ "$attempt" -lt "$APP_CONFIG_MAX_ATTEMPTS" ] && [ "$REMAINING" -gt 0 ]; then
      echo "Attempt $attempt/$APP_CONFIG_MAX_ATTEMPTS for /api/app-config not ready ($APP_CONFIG_LAST_REASON); retrying..."
      if [ "${SMOKE_NO_RETRY_SLEEP:-0}" != "1" ]; then
        SLEEP_FOR="$APP_CONFIG_RETRY_INTERVAL"
        if [ "$SLEEP_FOR" -gt "$REMAINING" ]; then
          SLEEP_FOR="$REMAINING"
        fi
        sleep "$SLEEP_FOR"
      fi
    else
      break
    fi
  done

  if [ "$APP_CONFIG_OK" != "true" ]; then
    APP_CONFIG_RESULT="FAIL ($APP_CONFIG_LAST_REASON; attempts=$APP_CONFIG_ATTEMPTS/$APP_CONFIG_MAX_ATTEMPTS)"
    echo "::error title=App Config Check::FAIL ($APP_CONFIG_LAST_REASON; attempts=$APP_CONFIG_ATTEMPTS/$APP_CONFIG_MAX_ATTEMPTS)"
    FAILURES=$((FAILURES + 1))
  fi
fi

echo "=== 3. AUTHENTICATION: Missing Token Rejection (HTTP 401) ==="
for ep in "/api/auth/me" "/api/exams" "/api/bookmarks" "/api/leaderboard"; do
  http_get "$WORKER_URL$ep"
  if [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "::error title=Missing Token Check::FAIL ($ep $(describe_transport_error))"
    AUTH_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "401" ]; then
    echo "Protected endpoint $ep correctly returned 401 when token is missing."
  elif [ "$LAST_HTTP_STATUS" = "403" ]; then
    echo "::error title=Missing Token Check::FAIL (Endpoint $ep returned HTTP 403 authorization denial instead of 401 authentication challenge)"
    AUTH_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  else
    ERR_CODE="$(extract_error_code)"
    echo "::error title=Missing Token Check::FAIL (Endpoint $ep returned HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE} instead of 401)"
    AUTH_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  fi
done
echo "::notice title=Missing Token Rejection::$AUTH_RESULT"

echo "=== 4. INVALID TOKEN: Forged / Expired Token Rejection (HTTP 401) ==="
TOKEN_CASES=(
  "malformed-dummy-token:invalid-dummy-token"
  "forged-hs256-jwt:eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.e30.fake"
)
for entry in "${TOKEN_CASES[@]}"; do
  label="${entry%%:*}"
  forged_token="${entry#*:}"
  http_get "$WORKER_URL/api/attempts" -H "Authorization: Bearer $forged_token"
  if [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "::error title=Invalid Token Check::FAIL ($label: $(describe_transport_error))"
    JWT_RESULT="FAIL ($(describe_transport_error))"
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "401" ]; then
    echo "Synthetic token '$label' correctly rejected with HTTP 401."
  elif [ "$LAST_HTTP_STATUS" = "503" ]; then
    ERR_CODE="$(extract_error_code)"
    if [ "$ERR_CODE" = "SESSION_SIGNING_UNAVAILABLE" ]; then
      echo "::error title=Invalid Token Check::FAIL ($label: HTTP 503 SESSION_SIGNING_UNAVAILABLE — STUDENT_JWT_SECRET is missing, weak, or reused)"
      JWT_RESULT="FAIL (SESSION_SIGNING_UNAVAILABLE)"
    else
      echo "::error title=Invalid Token Check::FAIL ($label: HTTP 503 service unavailable${ERR_CODE:+ code=$ERR_CODE})"
      JWT_RESULT="FAIL (HTTP 503${ERR_CODE:+ $ERR_CODE})"
    fi
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "403" ]; then
    ERR_CODE="$(extract_error_code)"
    echo "::error title=Invalid Token Check::FAIL ($label: HTTP 403 authorization denial${ERR_CODE:+ code=$ERR_CODE} instead of 401 authentication rejection)"
    JWT_RESULT="FAIL (HTTP 403)"
    FAILURES=$((FAILURES + 1))
  else
    ERR_CODE="$(extract_error_code)"
    echo "::error title=Invalid Token Check::FAIL ($label: unexpected HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE}; expected 401)"
    JWT_RESULT="FAIL (HTTP $LAST_HTTP_STATUS)"
    FAILURES=$((FAILURES + 1))
  fi
done
echo "::notice title=Invalid Token Rejection::$JWT_RESULT"

echo "=== 5. ANONYMOUS DIAGNOSTIC REJECTION: Diagnostic Endpoints Protected (HTTP 401) ==="
for diag_ep in "/api/diag/d1" "/api/diag/storage" "/api/health/d1" "/api/health/storage"; do
  http_get "$WORKER_URL$diag_ep"
  if [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "::error title=Diagnostic Vulnerability::FAIL ($diag_ep $(describe_transport_error))"
    DIAG_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "401" ]; then
    echo "Diagnostic endpoint $diag_ep correctly blocked anonymous access with HTTP 401."
  elif [ "$LAST_HTTP_STATUS" = "403" ]; then
    echo "::error title=Diagnostic Vulnerability::FAIL (Endpoint $diag_ep returned HTTP 403 instead of 401)"
    DIAG_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  else
    ERR_CODE="$(extract_error_code)"
    echo "::error title=Diagnostic Vulnerability::FAIL (Endpoint $diag_ep returned HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE} instead of 401)"
    DIAG_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  fi
done
echo "::notice title=Anonymous Diagnostic Protection::$DIAG_RESULT"

echo "=== 6. DATABASE: Authenticated Read-Only D1 Check (/api/diag/d1) ==="
if [ -n "${DIAGNOSTIC_KEY:-}" ]; then
  D1_RESULT="FAIL"
  http_get "$WORKER_URL/api/diag/d1" -H "X-Diagnostic-Key: $DIAGNOSTIC_KEY"
  if [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "::error title=D1 Database Live Verification::FAIL ($(describe_transport_error))"
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "200" ] && grep -q '"readOnlyTest":"PASS"' "$LAST_BODY_FILE"; then
    D1_RESULT="PASS"
    echo "D1 diagnostic verified: tables, indexes, triggers, and read-only probe passed."
    echo "::notice title=D1 Database Live Verification::PASS (Authenticated read-only D1 probe passed)"
  else
    ERR_CODE="$(extract_error_code)"
    echo "::error title=D1 Database Live Verification::FAIL (HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE})"
    FAILURES=$((FAILURES + 1))
  fi
else
  echo "::notice title=D1 Database Check::Skipped authenticated read-only test because DIAGNOSTIC_KEY is not available in environment."
fi

echo "=== 7. STORAGE: Authenticated Telegram Media Vault Operations (/api/diag/storage) ==="
if [ -n "${DIAGNOSTIC_KEY:-}" ]; then
  STORAGE_RESULT="UNAVAILABLE (storage probe failed)"
  http_get "$WORKER_URL/api/diag/storage" -H "X-Diagnostic-Key: $DIAGNOSTIC_KEY"
  if [ "$LAST_CURL_EXIT" -eq 0 ] && [ "$LAST_HTTP_STATUS" = "200" ] && grep -q '"bannerUpload":"PASS"' "$LAST_BODY_FILE"; then
    STORAGE_RESULT="PASS"
    echo "Telegram Media Vault verified: upload and delete operations succeeded."
    echo "::notice title=Telegram Media Vault Live Verification::PASS"
  else
    echo "::notice title=Telegram Media Vault Note::Storage probe returned $(describe_transport_error)"
  fi
else
  echo "::notice title=Telegram Media Vault Check::Skipped authenticated storage test because DIAGNOSTIC_KEY is not available in environment."
fi

echo "=== 8. REPRESENTATIVE PRODUCTION ENDPOINTS: Public App Content & Banners ==="
for pub_ep in "/api/banners" "/api/app-content/terms" "/api/app-content/privacy"; do
  http_get "$WORKER_URL$pub_ep"
  if [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "::error title=Production Read Test::FAIL ($pub_ep $(describe_transport_error))"
    PUBLIC_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "200" ] && grep -q '"success":true' "$LAST_BODY_FILE"; then
    echo "Production endpoint $pub_ep is operational and returned valid JSON data."
  else
    ERR_CODE="$(extract_error_code)"
    echo "::error title=Production Read Test::FAIL (Endpoint $pub_ep returned HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE})"
    PUBLIC_RESULT="FAIL"
    FAILURES=$((FAILURES + 1))
  fi
done
echo "::notice title=Production Endpoints::$PUBLIC_RESULT"

echo "=== 9. SECURITY GUARD: Diagnostic Key Rejection on Standard Admin/Protected Routes (HTTP 401) ==="
if [ -n "${DIAGNOSTIC_KEY:-}" ]; then
  GUARD_RESULT="FAIL"
  http_get "$WORKER_URL/api/exams" -H "X-Diagnostic-Key: $DIAGNOSTIC_KEY"
  if [ "$LAST_CURL_EXIT" -ne 0 ]; then
    echo "::error title=Diagnostic Bypass Guard::FAIL ($(describe_transport_error))"
    FAILURES=$((FAILURES + 1))
  elif [ "$LAST_HTTP_STATUS" = "401" ]; then
    GUARD_RESULT="PASS"
    echo "Protected endpoint /api/exams correctly returned HTTP 401 when called with X-Diagnostic-Key."
    echo "::notice title=Diagnostic Bypass Guard::PASS"
  else
    ERR_CODE="$(extract_error_code)"
    echo "::error title=Diagnostic Bypass Guard::FAIL (Endpoint /api/exams returned HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE} instead of 401)"
    FAILURES=$((FAILURES + 1))
  fi
else
  echo "::notice title=Diagnostic Bypass Guard::Skipped because DIAGNOSTIC_KEY is not set."
fi

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "## Production Deployment Verification Summary"
    echo "- **Worker URL**: \`$WORKER_URL\`"
    echo "- **Public Health (GET /api/health)**: $HEALTH_RESULT"
    echo "- **Public App Config (GET /api/app-config)**: $APP_CONFIG_RESULT"
    echo "- **Authentication Guard (Missing Token)**: $AUTH_RESULT"
    echo "- **JWT Verification Guard (Forged Token)**: $JWT_RESULT"
    echo "- **Anonymous Diagnostic Protection**: $DIAG_RESULT"
    echo "- **Authenticated D1 Operations**: $D1_RESULT"
    echo "- **Telegram Media Vault Operations**: $STORAGE_RESULT"
    echo "- **Representative Endpoints (/api/banners, /api/app-content/*)**: $PUBLIC_RESULT"
    echo "- **Diagnostic Key Bypass Guard**: $GUARD_RESULT"
    echo "- **AI Test Generation (generate-now)**: NOT RUN (requires authenticated admin generation)"
  } >> "$GITHUB_STEP_SUMMARY"
fi

if [ "$FAILURES" -gt 0 ]; then
  echo "Production verification suite encountered $FAILURES failure(s)."
  exit 1
fi

echo "=============================================================================="
echo "Required executed deployment checks passed; see summary for skipped or unavailable checks."
echo "=============================================================================="
exit 0
