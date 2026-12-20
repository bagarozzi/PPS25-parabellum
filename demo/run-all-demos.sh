#!/usr/bin/env bash
# End-to-end Linux/macOS cluster demonstrations:
#   1. Scale-Out & Location Transparency (3 -> 4 nodes)
#   2. Hard Node Crash & Per-Turn Event-Sourced Recovery
#   3. Network Partition & Split-Brain Resolution (keep-majority)
set -euo pipefail

GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
RUN_ID="$(date +%s)"

auth_token() {
  local user="$1"
  local pass="parabellum123"
  curl -fsS -X POST "$GATEWAY/register" -H "Content-Type: application/json" \
    -d "{\"username\":\"$user\",\"password\":\"$pass\"}" >/dev/null 2>&1 || true
  curl -fsS -X POST "$GATEWAY/login" -H "Content-Type: application/json" \
    -d "{\"username\":\"$user\",\"password\":\"$pass\"}" \
    | python3 -c 'import sys, json; print(json.load(sys.stdin)["token"])'
}

ANNA_TOKEN="$(auth_token demo_anna)"
LUCA_TOKEN="$(auth_token demo_luca)"

echo "=== [Demo 1] Scale-Out & Location Transparency ==="
curl -fsS "$GATEWAY/cluster/status" | python3 -m json.tool
for i in $(seq 1 6); do
  curl -fsS -X POST "$GATEWAY/matches/sh-scale-$RUN_ID-$i?players=demo_anna,demo_luca&soldiers=2" \
    -H "Authorization: Bearer $ANNA_TOKEN" >/dev/null
  curl -fsS "$GATEWAY/matches/sh-scale-$RUN_ID-$i" -H "Authorization: Bearer $ANNA_TOKEN" \
    | python3 -c 'import sys, json; d=json.load(sys.stdin); print(d["matchId"], "->", d["hostNode"])'
done

docker compose --profile scaleout up -d node4
echo "Waiting for node4 to join Up..."
for _ in $(seq 1 30); do
  COUNT="$(curl -fsS "$GATEWAY/cluster/status" | python3 -c 'import sys, json; print(len(json.load(sys.stdin)["upMembers"]))')"
  [ "$COUNT" -ge 4 ] && break
  sleep 2
done
curl -fsS "$GATEWAY/cluster/status" | python3 -m json.tool

echo "=== [Demo 2] Hard Node Crash & Event-Sourced Recovery ==="
CRASH_MATCH="sh-crash-$RUN_ID"
curl -fsS -X POST "$GATEWAY/matches/$CRASH_MATCH?players=demo_anna,demo_luca&soldiers=2" \
  -H "Authorization: Bearer $ANNA_TOKEN" >/dev/null
HOST_NODE="$(curl -fsS "$GATEWAY/matches/$CRASH_MATCH" -H "Authorization: Bearer $ANNA_TOKEN" \
  | python3 -c 'import sys, json; print(json.load(sys.stdin)["hostNode"])')"
HOST_SHORT="$(echo "$HOST_NODE" | sed -E 's/.*@([^:]+):.*/\1/')"
CONTAINER="parabellum-$HOST_SHORT"
echo "Match $CRASH_MATCH hosted on $HOST_NODE ($CONTAINER); killing $CONTAINER..."
docker kill "$CONTAINER" >/dev/null

for _ in $(seq 1 20); do
  sleep 2
  STILL_UP="$(curl -fsS "$GATEWAY/cluster/status" 2>/dev/null | python3 -c "import sys, json; print('$HOST_NODE' in json.load(sys.stdin)['upMembers'])" 2>/dev/null || echo True)"
  [ "$STILL_UP" = "False" ] && break
done

curl -fsS "$GATEWAY/matches/$CRASH_MATCH" -H "Authorization: Bearer $LUCA_TOKEN" \
  | python3 -c 'import sys, json; d=json.load(sys.stdin); print("Recovered on:", d["hostNode"], "turn:", d["snapshot"]["turn"]["owner"])'
docker start "$CONTAINER" >/dev/null

echo "=== [Demo 3] Network Partition & Split-Brain Resolution ==="
docker compose --profile scaleout stop node4 >/dev/null 2>&1 || true
sleep 8
docker network disconnect parabellum-net parabellum-node3
echo "Waiting for Split-Brain Resolver to down isolated parabellum-node3..."
sleep 15
curl -fsS "$GATEWAY/cluster/status" | python3 -m json.tool
docker logs --tail 15 parabellum-node3 2>&1 | grep -E "SplitBrainResolver|SBR|Down|Shutting down" || true
docker network connect --alias node3 --alias parabellum-node parabellum-net parabellum-node3 2>/dev/null || true
docker start parabellum-node3 >/dev/null
