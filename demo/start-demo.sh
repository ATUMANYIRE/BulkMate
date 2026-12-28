#!/usr/bin/env bash
# Local demonstration stack: PostgreSQL + Redis (Docker), the backend, demo data, and the web app on http://localhost:3000.
# Every run starts from an EMPTY demo database and fetches products from the stores again (needs internet). Ctrl-C stops it.
#   KEEP=1 ./demo/start-demo.sh    keep the previous data, fetch nothing
#   SHARE=1 ./demo/start-demo.sh   also serve the web app to your Wi-Fi, so a friend can open your links (random password)
# Real e-mail (password reset): copy demo/mail.env.example to demo/mail.env and fill it in.
# Local use only: "dev" profile with simulated payments, and new accounts can book without confirming an e-mail.
set -euo pipefail
cd "$(dirname "$0")/.."

export PROJECT="${PROJECT:-bulkmate-demo}" WEB_PORT="${WEB_PORT:-3000}"
export POSTGRES_PASSWORD=dev-only-demo-postgres POSTGRES_HOST_PORT="${POSTGRES_HOST_PORT:-55432}" REDIS_HOST_PORT="${REDIS_HOST_PORT:-56379}"
export MARKET_CURRENCY="${MARKET_CURRENCY:-USD}"
export JWT_SECRET; JWT_SECRET="$(openssl rand -base64 48)"
API_PORT="${API_PORT:-8080}" DIST="${DIST:-dist}"
ORIGINS="http://localhost:$WEB_PORT,http://127.0.0.1:$WEB_PORT" HOST=localhost PUBLIC_URL="http://localhost:$WEB_PORT"
if [ "${SHARE:-}" = 1 ]; then
  IP="$(ipconfig getifaddr en0 || ipconfig getifaddr en1)" || { echo "No Wi-Fi address found." >&2; exit 1; }
  HOST=0.0.0.0 PUBLIC_URL="http://$IP:$WEB_PORT" ORIGINS="$ORIGINS,http://$IP:$WEB_PORT"
  export DEMO_PASSWORD="${DEMO_PASSWORD:-Demo-$(openssl rand -hex 6)-1}"   # others on the network can reach the sign-in page
fi
export DEMO_PASSWORD="${DEMO_PASSWORD:-DevPassword-123}"

# shellcheck disable=SC1091
[ -f demo/mail.env ] && { set -a; . demo/mail.env; set +a; }
if [ -n "${MAIL_HOST:-}" ] && [ "${MAIL_PORT:-587}" = 587 ]; then # STARTTLS or nothing: never send the password in clear
  export SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH=true SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_ENABLE=true SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_REQUIRED=true
fi

for port in "$API_PORT" "$WEB_PORT"; do
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Port $port is in use: a demo is probably still running. Press Ctrl-C in its terminal first." >&2; exit 1; fi
done
[ -n "${JAR:-}" ] || { ./gradlew -q bootJar; JAR=build/libs/bulkmate.jar; }
[ -d frontend/node_modules ] || (cd frontend && npm ci)
(cd frontend && npx tsc --noEmit && npx vite build --outDir "$DIST" --emptyOutDir)

compose() { docker compose -p "$PROJECT" "$@"; }
API_PID=
cleanup() { [ -n "$API_PID" ] && kill "$API_PID" 2>/dev/null; wait 2>/dev/null; compose stop >/dev/null 2>&1; }
trap cleanup EXIT
[ "${KEEP:-}" = 1 ] || compose down -v >/dev/null 2>&1 || true
compose up -d --wait postgres redis

LOG="demo/${PROJECT}.log"
SPRING_PROFILES_ACTIVE=dev DEV_SEED=false SERVER_ADDRESS=127.0.0.1 PORT="$API_PORT" \
DATABASE_URL="jdbc:postgresql://127.0.0.1:$POSTGRES_HOST_PORT/bulkmate" DATABASE_USER=bulkmate DATABASE_PASSWORD="$POSTGRES_PASSWORD" \
REDIS_HOST=127.0.0.1 REDIS_PORT="$REDIS_HOST_PORT" PUBLIC_BASE_URL="$PUBLIC_URL" CORS_ALLOWED_ORIGINS="$ORIGINS" \
REQUIRE_EMAIL_VERIFICATION=false BULKMATE_RATELIMIT_AUTHPERMINUTE=120 BULKMATE_RATELIMIT_SUBMITPERMINUTE=60 BULKMATE_RATELIMIT_APIPERMINUTE=3000 \
BOOTSTRAP_ADMIN_EMAIL=admin@demo.bulkmate.local BOOTSTRAP_ADMIN_PASSWORD="$DEMO_PASSWORD" \
java -jar "$JAR" > "$LOG" 2>&1 &
API_PID=$!

echo "Starting the backend (log: $LOG)…"
until curl -fsS "http://127.0.0.1:$API_PORT/actuator/health/readiness" >/dev/null 2>&1; do
  kill -0 "$API_PID" 2>/dev/null || { tail -30 "$LOG" >&2; exit 1; }
  sleep 2
done
[ "${KEEP:-}" = 1 ] || API="http://127.0.0.1:$API_PORT" node demo/seed.mjs

echo "BulkMate is running at $PUBLIC_URL  (Ctrl-C to stop)"
cd frontend && API_PROXY_TARGET="http://127.0.0.1:$API_PORT" npx vite preview --outDir "$DIST" --host "$HOST" --port "$WEB_PORT" --bypass-lock
