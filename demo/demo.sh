#!/usr/bin/env bash
# Cluster demonstrations: bash demo/demo.sh [all|scale-out|crash-recovery|network-partition]
set -euo pipefail

SCENARIO="${1:-all}"
GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
RUN_ID="$(date +%s)"

auth_token() {
  local body="{\"username\":\"$1\",\"password\":\"parabellum123\"}"
  curl -fsS -X POST "$GATEWAY/register" -H "Content-Type: application/json" -d "$body" >/dev/null 2>&1 || true
  curl -fsS -X POST "$GATEWAY/login" -H "Content-Type: application/json" -d "$body" \
    | python3 -c 'import sys, json; print(json.load(sys.stdin)["token"])'
}

ANNA_TOKEN="$(auth_token demo_anna)"
LUCA_TOKEN="$(auth_token demo_luca)"

if [ "$SCENARIO" = "all" ] || [ "$SCENARIO" = "scale-out" ]; then
  echo "=== [Demo 1] Scale-Out & Shard Rebalancing ==="
  curl -fsS "$GATEWAY/cluster/status" | python3 -m json.tool
  for i in $(seq 1 6); do
    curl -fsS -X POST "$GATEWAY/matches/sh-scale-$RUN_ID-$i?players=demo_anna,demo_luca&soldiers=2" -H "Authorization: Bearer $ANNA_TOKEN" >/dev/null
    curl -fsS "$GATEWAY/matches/sh-scale-$RUN_ID-$i" -H "Authorization: Bearer $ANNA_TOKEN" \
      | python3 -c 'import sys, json; d=json.load(sys.stdin); print(d["matchId"], "->", d["hostNode"])'
  done
  docker compose --profile scaleout up -d node4
  for _ in $(seq 1 30); do
    COUNT="$(curl -fsS "$GATEWAY/cluster/status" | python3 -c 'import sys, json; print(len(json.load(sys.stdin)["upMembers"]))')"
    [ "$COUNT" -ge 4 ] && break
    sleep 2
  done
  curl -fsS "$GATEWAY/cluster/status" | python3 -m json.tool
fi

if [ "$SCENARIO" = "all" ] || [ "$SCENARIO" = "crash-recovery" ]; then
  echo "=== [Demo 2] Node Crash & Event-Sourced Recovery ==="
  M="sh-crash-$RUN_ID"
  curl -fsS -X POST "$GATEWAY/matches/$M?players=demo_anna,demo_luca&soldiers=2" -H "Authorization: Bearer $ANNA_TOKEN" >/dev/null
  HOST="$(curl -fsS "$GATEWAY/matches/$M" -H "Authorization: Bearer $ANNA_TOKEN" | python3 -c 'import sys, json; print(json.load(sys.stdin)["hostNode"])')"
  CONTAINER="parabellum-$(echo "$HOST" | sed -E 's/.*@([^:]+):.*/\1/')"
  echo "Match $M hosted on $HOST ($CONTAINER); killing $CONTAINER..."
  docker kill "$CONTAINER" >/dev/null
  for _ in $(seq 1 20); do
    sleep 2
    STILL="$(curl -fsS "$GATEWAY/cluster/status" 2>/dev/null | python3 -c "import sys, json; print('$HOST' in json.load(sys.stdin)['upMembers'])" 2>/dev/null || echo True)"
    [ "$STILL" = "False" ] && break
  done
  curl -fsS "$GATEWAY/matches/$M" -H "Authorization: Bearer $LUCA_TOKEN" \
    | python3 -c 'import sys, json; d=json.load(sys.stdin); print("Recovered on:", d["hostNode"], "turn:", d["snapshot"]["turn"]["owner"])'
  docker start "$CONTAINER" >/dev/null
fi

if [ "$SCENARIO" = "all" ] || [ "$SCENARIO" = "network-partition" ]; then
  echo "=== [Demo 3] Network Partition & Split-Brain Resolver ==="
  docker compose --profile scaleout stop node4 >/dev/null 2>&1 || true
  sleep 8
  docker network disconnect parabellum-net parabellum-node3
  sleep 15
  curl -fsS "$GATEWAY/cluster/status" | python3 -m json.tool
  docker logs --tail 10 parabellum-node3 2>&1 | grep -E "SplitBrainResolver|SBR|Down|Shutting down" || true
  docker network connect --alias node3 --alias parabellum-node parabellum-net parabellum-node3 2>/dev/null || true
  docker start parabellum-node3 >/dev/null
fi
