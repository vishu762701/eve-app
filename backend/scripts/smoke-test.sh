#!/usr/bin/env bash
set -e

# ==============================================================================
# Eve Mock Test App — Live Production Verification Suite
# Supports local fixture overrides via WORKER_URL, SMOKE_CONNECT_TIMEOUT,
# SMOKE_MAX_TIME, SMOKE_REQUIRE_APP_CONFIG=1, SMOKE_APP_CONFIG_MAX_ATTEMPTS,
# SMOKE_APP_CONFIG_RETRY_INTERVAL, and SMOKE_APP_CONFIG_MAX_WAIT_SECONDS.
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

# Test-only deterministic clock override: strictly restricted to loopback/stub
# fixture URLs so it can never alter or weaken production readiness checks.
TEST_CLOCK_FILE=""
if [ -n "${SMOKE_TEST_CLOCK_FILE:-}" ]; then
  case "${WORKER_URL:-}" in
    http://127.0.0.1*|http://localhost*|http://stub.local*)
      if [ ! -f "$SMOKE_TEST_CLOCK_FILE" ]; then
        echo "::error title=Smoke Test Configuration::FAIL (SMOKE_TEST_CLOCK_FILE does not exist)"
        exit 1
      fi
      TEST_CLOCK_FILE="$SMOKE_TEST_CLOCK_FILE"
      ;;
    *)
      echo "::error title=Smoke Test Configuration::FAIL (SMOKE_TEST_CLOCK_FILE is only allowed for loopback/stub fixture URLs)"
      exit 1
      ;;
  esac
fi

LAST_MONOTONIC_MS=0
NOW_MS=0
CLOCK_SOURCE=""
if [ -n "$TEST_CLOCK_FILE" ]; then
  CLOCK_SOURCE="test_file"
elif command -v python3 >/dev/null 2>&1 && python3 -c 'import time; print(int(time.monotonic() * 1000))' >/dev/null 2>&1; then
  CLOCK_SOURCE="python3_monotonic"
elif command -v node >/dev/null 2>&1 && node -e 'process.stdout.write(String(process.hrtime.bigint() / 1000000n))' >/dev/null 2>&1; then
  CLOCK_SOURCE="node_hrtime"
elif [ -n "${EPOCHREALTIME:-}" ]; then
  CLOCK_SOURCE="epochrealtime"
else
  CLOCK_SOURCE="date"
fi

read_now_ms() {
  local cur=""
  case "$CLOCK_SOURCE" in
    test_file)
      IFS= read -r cur < "$TEST_CLOCK_FILE" || true
      cur="${cur//[[:space:]]/}"
      ;;
    python3_monotonic)
      cur="$(python3 -c 'import time; print(int(time.monotonic() * 1000))' 2>/dev/null || true)"
      ;;
    node_hrtime)
      cur="$(node -e 'process.stdout.write(String(process.hrtime.bigint() / 1000000n))' 2>/dev/null || true)"
      ;;
    epochrealtime)
      if [[ "${EPOCHREALTIME:-}" =~ ^([0-9]+)\.([0-9]{1,3}) ]]; then
        local frac="${BASH_REMATCH[2]}"
        while [ "${#frac}" -lt 3 ]; do frac="${frac}0"; done
        cur="$(( 10#${BASH_REMATCH[1]} * 1000 + 10#$frac ))"
      fi
      ;;
    *)
      cur="$(date +%s%3N 2>/dev/null || true)"
      if ! [[ "$cur" =~ ^[0-9]+$ ]]; then
        cur="$(node -e 'process.stdout.write(String(Date.now()))')"
      fi
      ;;
  esac
  if [[ "$cur" =~ ^[0-9]+$ ]]; then
    if [ "$CLOCK_SOURCE" != "test_file" ] && [ "$cur" -lt "$LAST_MONOTONIC_MS" ]; then
      NOW_MS="$LAST_MONOTONIC_MS"
    else
      NOW_MS="$cur"
      LAST_MONOTONIC_MS="$cur"
    fi
  fi
}

parse_seconds_to_ms() {
  local val="$1"
  if [[ "$val" =~ ^([0-9]+)$ ]]; then
    echo "$(( 10#$val * 1000 ))"
  elif [[ "$val" =~ ^([0-9]+)\.([0-9]{1,3})$ ]]; then
    local frac="${BASH_REMATCH[2]}"
    while [ "${#frac}" -lt 3 ]; do frac="${frac}0"; done
    echo "$(( 10#${BASH_REMATCH[1]} * 1000 + 10#$frac ))"
  else
    echo ""
  fi
}

format_ms_as_seconds() {
  local ms="$1"
  if [ "$ms" -le 0 ]; then
    echo "0"
    return
  fi
  local sec="$(( ms / 1000 ))"
  local rem="$(( ms % 1000 ))"
  if [ "$rem" -eq 0 ]; then
    echo "$sec"
  else
    printf '%d.%03d' "$sec" "$rem" | sed 's/0*$//'
  fi
}

# Uses `-w "\nHTTP_STATUS:%{http_code}"` on stdout so both real curl and local
# stubbed curl harnesses work identically without hiding curl exit codes.
http_get_with_timeout() {
  local req_connect_timeout="$1"
  local req_max_time="$2"
  local url="$3"
  shift 3
  local raw=""
  : > "$LAST_BODY_FILE"
  LAST_HTTP_STATUS="000"
  LAST_CURL_EXIT=0
  set +e
  raw="$(curl --connect-timeout "$req_connect_timeout" --max-time "$req_max_time" -s -w "\nHTTP_STATUS:%{http_code}" "$@" "$url" 2>"$TMP_DIR/curl_err.txt")"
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

http_get() {
  http_get_with_timeout "$CONNECT_TIMEOUT" "$MAX_TIME" "$@"
}

# Only genuine transient network/transport errors are retryable; deterministic
# curl config/protocol errors and permanent TLS certificate errors fail fast.
is_retryable_curl_exit() {
  case "$1" in
    6|7|18|28|35|52|55|56|92)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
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
  case "$LAST_CURL_EXIT" in
    0)
      echo "HTTP_${LAST_HTTP_STATUS}"
      ;;
    28)
      echo "NETWORK_TIMEOUT (curl exit 28)"
      ;;
    51|58|59|60|66|77|80|82|83|90|91)
      echo "TLS_CERT_ERROR (curl exit $LAST_CURL_EXIT)"
      ;;
    1|2|3|4|5|43|45|48|49)
      echo "CURL_CONFIG_ERROR (curl exit $LAST_CURL_EXIT)"
      ;;
    *)
      echo "NETWORK_ERROR (curl exit $LAST_CURL_EXIT)"
      ;;
  esac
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
  APP_CONFIG_MAX_ATTEMPTS="${SMOKE_APP_CONFIG_MAX_ATTEMPTS:-6}"
  APP_CONFIG_RETRY_INTERVAL="${SMOKE_APP_CONFIG_RETRY_INTERVAL:-3}"
  APP_CONFIG_MAX_WAIT_SECONDS="${SMOKE_APP_CONFIG_MAX_WAIT_SECONDS:-45}"
  APP_CONFIG_RETRY_INTERVAL_MS="$(parse_seconds_to_ms "$APP_CONFIG_RETRY_INTERVAL")"
  APP_CONFIG_MAX_WAIT_MS="$(parse_seconds_to_ms "$APP_CONFIG_MAX_WAIT_SECONDS")"
  CONNECT_TIMEOUT_MS="$(parse_seconds_to_ms "$CONNECT_TIMEOUT")"
  MAX_TIME_MS="$(parse_seconds_to_ms "$MAX_TIME")"
  APP_CONFIG_OK="false"
  APP_CONFIG_ATTEMPTS=0
  APP_CONFIG_LAST_REASON="unknown"

  if ! [[ "$APP_CONFIG_MAX_ATTEMPTS" =~ ^[1-9][0-9]*$ ]] \
    || [ -z "$APP_CONFIG_RETRY_INTERVAL_MS" ] \
    || [ -z "$APP_CONFIG_MAX_WAIT_MS" ] || [ "$APP_CONFIG_MAX_WAIT_MS" -le 0 ] \
    || [ -z "$CONNECT_TIMEOUT_MS" ] || [ "$CONNECT_TIMEOUT_MS" -le 0 ] \
    || [ -z "$MAX_TIME_MS" ] || [ "$MAX_TIME_MS" -le 0 ]; then
    APP_CONFIG_LAST_REASON="Invalid readiness timeout/retry configuration"
  else
    read_now_ms
    APP_CONFIG_START_MS="$NOW_MS"
    APP_CONFIG_DEADLINE_MS="$(( APP_CONFIG_START_MS + APP_CONFIG_MAX_WAIT_MS ))"

    for attempt in $(seq 1 "$APP_CONFIG_MAX_ATTEMPTS"); do
      read_now_ms
      BEFORE_MS="$NOW_MS"
      REMAINING_MS="$(( APP_CONFIG_DEADLINE_MS - BEFORE_MS ))"
      if [ "$REMAINING_MS" -le 0 ]; then
        ELAPSED_S="$(format_ms_as_seconds $(( BEFORE_MS - APP_CONFIG_START_MS )))"
        if [ "$APP_CONFIG_ATTEMPTS" -eq 0 ]; then
          APP_CONFIG_LAST_REASON="Public /api/app-config readiness deadline expired before attempt 1 (${ELAPSED_S}s >= ${APP_CONFIG_MAX_WAIT_SECONDS}s)"
        else
          APP_CONFIG_LAST_REASON="${APP_CONFIG_LAST_REASON}; readiness deadline exceeded before attempt $attempt (${ELAPSED_S}s >= ${APP_CONFIG_MAX_WAIT_SECONDS}s)"
        fi
        break
      fi

      REQ_MAX_MS="$MAX_TIME_MS"
      if [ "$REMAINING_MS" -lt "$REQ_MAX_MS" ]; then
        REQ_MAX_MS="$REMAINING_MS"
      fi
      REQ_CONNECT_MS="$CONNECT_TIMEOUT_MS"
      if [ "$REQ_MAX_MS" -lt "$REQ_CONNECT_MS" ]; then
        REQ_CONNECT_MS="$REQ_MAX_MS"
      fi
      REQ_CONNECT_ARG="$(format_ms_as_seconds "$REQ_CONNECT_MS")"
      REQ_MAX_ARG="$(format_ms_as_seconds "$REQ_MAX_MS")"

      APP_CONFIG_ATTEMPTS="$attempt"
      RETRYABLE="false"
      http_get_with_timeout "$REQ_CONNECT_ARG" "$REQ_MAX_ARG" "$WORKER_URL/api/app-config"

      read_now_ms
      AFTER_MS="$NOW_MS"
      ELAPSED_MS="$(( AFTER_MS - APP_CONFIG_START_MS ))"
      ELAPSED_S="$(format_ms_as_seconds "$ELAPSED_MS")"
      REMAINING_MS="$(( APP_CONFIG_DEADLINE_MS - AFTER_MS ))"

      if [ "$REMAINING_MS" -le 0 ]; then
        if [ "$LAST_CURL_EXIT" -ne 0 ]; then
          APP_CONFIG_LAST_REASON="$(describe_transport_error); readiness deadline exceeded (${ELAPSED_S}s >= ${APP_CONFIG_MAX_WAIT_SECONDS}s)"
        elif [ "$LAST_HTTP_STATUS" = "200" ]; then
          APP_CONFIG_LAST_REASON="Public /api/app-config responded after readiness deadline (${ELAPSED_S}s >= ${APP_CONFIG_MAX_WAIT_SECONDS}s)"
        else
          ERR_CODE="$(extract_error_code)"
          APP_CONFIG_LAST_REASON="HTTP $LAST_HTTP_STATUS${ERR_CODE:+ code=$ERR_CODE}; readiness deadline exceeded (${ELAPSED_S}s >= ${APP_CONFIG_MAX_WAIT_SECONDS}s)"
        fi
        break
      fi

      if [ "$LAST_CURL_EXIT" -ne 0 ]; then
        APP_CONFIG_LAST_REASON="$(describe_transport_error)"
        if is_retryable_curl_exit "$LAST_CURL_EXIT"; then
          RETRYABLE="true"
        else
          RETRYABLE="false"
        fi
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
              const botPresent = Object.prototype.hasOwnProperty.call(d, "telegramAuthBotUsername") && d.telegramAuthBotUsername !== undefined;
              const urlPresent = Object.prototype.hasOwnProperty.call(d, "telegramAuthWebAppUrl") && d.telegramAuthWebAppUrl !== undefined;
              const typeLabel = (v) => (v === null ? "null" : Array.isArray(v) ? "array" : typeof v);
              if (botPresent && typeof d.telegramAuthBotUsername !== "string") {
                process.stdout.write(`invalid_type(bot=${typeLabel(d.telegramAuthBotUsername)},url=${urlPresent ? typeLabel(d.telegramAuthWebAppUrl) : "missing"})`);
                return;
              }
              if (urlPresent && typeof d.telegramAuthWebAppUrl !== "string") {
                process.stdout.write(`invalid_type(bot=${botPresent ? typeLabel(d.telegramAuthBotUsername) : "missing"},url=${typeLabel(d.telegramAuthWebAppUrl)})`);
                return;
              }
              const rawBotStr = botPresent ? d.telegramAuthBotUsername.trim() : "";
              const cleanBot = rawBotStr.replace(/^@+/, "");
              const hasBot = /^[a-zA-Z][a-zA-Z0-9_]{4,31}$/.test(cleanBot);
              const botMissing = rawBotStr.length === 0;
              const rawUrlStr = urlPresent ? d.telegramAuthWebAppUrl.trim() : "";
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
          APP_CONFIG_RESULT="PASS (telegramAuth public config present; attempts=$attempt/$APP_CONFIG_MAX_ATTEMPTS; elapsed=${ELAPSED_S}s)"
          echo "Public /api/app-config verified (HTTP 200; telegramAuth public config present; attempts=$attempt/$APP_CONFIG_MAX_ATTEMPTS; elapsed=${ELAPSED_S}s)."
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

      if [ "$RETRYABLE" = "true" ] && [ "$attempt" -lt "$APP_CONFIG_MAX_ATTEMPTS" ] && [ "$REMAINING_MS" -gt 0 ]; then
        if [ "${SMOKE_NO_RETRY_SLEEP:-0}" = "1" ]; then
          echo "Attempt $attempt/$APP_CONFIG_MAX_ATTEMPTS for /api/app-config not ready ($APP_CONFIG_LAST_REASON); retrying..."
        else
          if [ "$APP_CONFIG_RETRY_INTERVAL_MS" -ge "$REMAINING_MS" ]; then
            REM_S="$(format_ms_as_seconds "$REMAINING_MS")"
            echo "Attempt $attempt/$APP_CONFIG_MAX_ATTEMPTS for /api/app-config not ready ($APP_CONFIG_LAST_REASON); remaining budget (${REM_S}s) is insufficient for retry interval (${APP_CONFIG_RETRY_INTERVAL}s); stopping retries."
            APP_CONFIG_LAST_REASON="${APP_CONFIG_LAST_REASON}; readiness deadline budget exhausted (${ELAPSED_S}s/${APP_CONFIG_MAX_WAIT_SECONDS}s)"
            break
          fi
          SLEEP_FOR="$(format_ms_as_seconds "$APP_CONFIG_RETRY_INTERVAL_MS")"
          echo "Attempt $attempt/$APP_CONFIG_MAX_ATTEMPTS for /api/app-config not ready ($APP_CONFIG_LAST_REASON); retrying in ${SLEEP_FOR}s..."
          sleep "$SLEEP_FOR"
        fi
      else
        break
      fi
    done
  fi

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
