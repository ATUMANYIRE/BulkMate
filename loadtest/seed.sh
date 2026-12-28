#!/usr/bin/env bash
# Creates the synthetic accounts and the browse/search/join groups for a load run. Needs curl + jq. Idempotent for accounts (re-login).
#   loadtest/seed.sh http://localhost:18080 bulkmate-load
set -euo pipefail
BASE=${1:-http://localhost:18080}
PROJECT=${2:-bulkmate-load}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/.out"; mkdir -p "$OUT"
PASS='DevPassword-123'
USERS=${LOAD_USERS:-120}; ORGS=5; BROWSE_GROUPS=${LOAD_BROWSE_GROUPS:-60}

register_login() {            # email name -> prints "id token"
  curl -sf -X POST "$BASE/api/v1/auth/register" -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"password\":\"$PASS\",\"displayName\":\"$2\"}" >/dev/null 2>&1 || true
  curl -sf -X POST "$BASE/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"password\":\"$PASS\"}" | jq -r '[.user.id, .accessToken] | @tsv'
}
export -f register_login; export BASE PASS

echo "registering $USERS users and $ORGS organizers ..."
seq 1 "$USERS" | xargs -P 4 -I{} bash -c 'register_login "lt-user-{}@loadtest.local" "Load User {}"' | jq -R 'split("\t") | {id: .[0], token: .[1]}' | jq -s '.' > "$OUT/users.json"
seq 1 "$ORGS" | xargs -P 4 -I{} bash -c 'register_login "lt-org-{}@loadtest.local" "Load Organizer {}"' | jq -R 'split("\t") | {id: .[0], token: .[1]}' | jq -s '.' > "$OUT/orgs.json"
echo "users: $(jq length "$OUT/users.json"), organizers: $(jq length "$OUT/orgs.json")"

echo "catalogue ..."
docker compose -p "$PROJECT" exec -T postgres psql -qAt -U bulkmate -d bulkmate < "$HERE/sql/seed-catalog.sql" | grep -E '^[0-9a-f-]{36}$' > "$OUT/variants.txt"
echo "variants: $(wc -l < "$OUT/variants.txt")"

echo "creating $BROWSE_GROUPS open groups ..."
DEADLINE=$(date -u -v+30d +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -d '+30 days' +%Y-%m-%dT%H:%M:%SZ)
: > "$OUT/groups.txt"
for i in $(seq 1 "$BROWSE_GROUPS"); do
  TOKEN=$(jq -r ".[$(( (i - 1) % ORGS ))].token" "$OUT/orgs.json")
  VARIANT=$(sed -n "${i}p" "$OUT/variants.txt")
  BODY=$(jq -n --arg v "$VARIANT" --arg t "Bulk $( [ $((i % 3)) -eq 0 ] && echo rice || ([ $((i % 3)) -eq 1 ] && echo sugar || echo cooking oil)) group $i" --arg d "$DEADLINE" \
    '{title:$t, description:"load test group", variantId:$v, targetQuantity:100000, minParticipants:1, maxQuantityPerUser:50, currency:"RWF", lockPolicy:"AT_DEADLINE", deadline:$d,
      paymentWindowHours:24, fulfillmentType:"PICKUP", pickupLocation:"Kigali hub", tiers:[{minQuantity:1,unitPrice:"1000"},{minQuantity:500,unitPrice:"900"},{minQuantity:5000,unitPrice:"800"}], publish:true}')
  curl -sf -X POST "$BASE/api/v1/groups" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "$BODY" | jq -r .id >> "$OUT/groups.txt"
done
echo "groups: $(wc -l < "$OUT/groups.txt")"
jq -n --slurpfile u "$OUT/users.json" --slurpfile o "$OUT/orgs.json" --rawfile g "$OUT/groups.txt" --rawfile v "$OUT/variants.txt" \
  '{users:$u[0], orgs:$o[0], groups:($g|split("\n")|map(select(length>0))), variants:($v|split("\n")|map(select(length>0)))}' > "$OUT/fixtures.json"
echo "wrote $OUT/fixtures.json"
