#!/usr/bin/env bash
# One load run, then the invariant checks.   loadtest/run.sh <scenarios,comma,separated> <vus> <duration> [project]
#   loadtest/run.sh browse,search 25 30s
# Needs the stack from docs/LOAD_TESTING.md to be up and seeded. Results land in loadtest/.out/results/.
set -uo pipefail
SCEN=${1:?scenarios}; VUS=${2:?vus}; DUR=${3:-30s}; PROJECT=${4:-bulkmate-load}
HERE=$(cd "$(dirname "$0")" && pwd); OUT="$HERE/.out/results"; mkdir -p "$OUT"
TAG="${SCEN//,/+}-${VUS}vu"
COMPOSE=(docker compose -p "$PROJECT" -f "$HERE/../docker-compose.yml" -f "$HERE/docker-compose.loadtest.yml" --env-file "$HERE/.env.load")
SECRET=$(grep '^SIMULATED_WEBHOOK_SECRET=' "$HERE/.env.load" | cut -d= -f2)

( while sleep 2; do docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' "${PROJECT}-app-1" "${PROJECT}-postgres-1" 2>/dev/null; done ) > "$OUT/$TAG.stats" &
SAMPLER=$!
docker run --rm --network "${PROJECT}_default" -v "$HERE:/work" -e BASE_URL=http://app:8080 -e WEBHOOK_SECRET="$SECRET" \
  -e SCENARIOS="$SCEN" -e VUS="$VUS" -e DURATION="$DUR" grafana/k6 run --quiet --summary-export "/work/.out/results/$TAG.json" /work/k6/scenarios.js > "$OUT/$TAG.txt" 2>&1
K6=$?
kill $SAMPLER 2>/dev/null; wait $SAMPLER 2>/dev/null

# let the outbox drain, and time it
T0=$(date +%s)
while :; do
  LEFT=$("${COMPOSE[@]}" exec -T postgres psql -qAt -U bulkmate -d bulkmate -c "select count(*) from outbox_events where status in ('PENDING','RETRY','PROCESSING')")
  [ "${LEFT:-1}" = 0 ] && break; [ $(( $(date +%s) - T0 )) -gt 300 ] && break; sleep 1
done
echo "k6 exit=$K6 outbox_left=$LEFT drain_wait_s=$(( $(date +%s) - T0 ))" | tee "$OUT/$TAG.invariants"
"${COMPOSE[@]}" exec -T postgres psql -qAt -F ' = ' -U bulkmate -d bulkmate < "$HERE/sql/invariants.sql" | tee -a "$OUT/$TAG.invariants"
exit $K6
