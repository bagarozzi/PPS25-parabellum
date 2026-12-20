# Distributed Parabellum

Distributed online multiplayer evolution of [PPS25-Parabellum](https://github.com/bagarozzi/PPS25-parabellum), developed for the **Distributed Systems** course (a.y. 2025–2026, University of Bologna).

Players control teams of soldiers and fire projectiles defined by mathematical trajectory functions (such as `sin(x) * 3`), coordinated in 2–4 player matches by a fault-tolerant, server-authoritative **Apache Pekko** cluster.

---

## Project Structure

The sbt build is organized into three modules:

| Module | Purpose |
| :--- | :--- |
| `core` | Headless game engine and rules (`MatchEngine`, `GameState`, `TeamManager`, Prolog map overlap checker, `fastparse` function parser), plain-data `GameSnapshot`, and JSON wire `protocol`. |
| `client` | ScalaFX desktop UI (`MenuView`, `OnlineView`, `GameView`, lobby & in-game chat) and reactive sessions (`LocalSession`, `RemoteSession` with automatic WebSocket reconnection). |
| `server` | Apache Pekko Cluster backend: sharded single-writer `UserEntity` and `MatchEntity` actors, per-turn JDBC event sourcing (H2 / PostgreSQL), Distributed PubSub `Topic` streams, Split-Brain Resolver (`keep-majority`), JWT + PBKDF2 security, and HTTP/WebSocket `Gateway`. |

---

## Prerequisites

- **JDK 21** (e.g. Eclipse Temurin 21)
- **sbt 2.0+** (for local builds and tests)
- **Docker & Docker Compose** (for the multi-node cluster, PostgreSQL, and Nginx load balancer deployment)

---

## Running Locally (Development Mode)

- `sbt test` — runs all unit, route, persistence, and multi-node cluster failover tests across `core`, `client`, and `server`.
- `sbt server/run` — starts a 2-node local Pekko cluster in one JVM (`127.0.0.1:8080` and `127.0.0.1:8081`) backed by an H2 file journal (`server/data/`). Pass ports for more nodes, e.g. `sbt "server/run 2551 2552 2553"`.
- `sbt client/run` — launches the ScalaFX desktop client.
- `sbt clean client/assembly` / `sbt clean server/assembly` — packages standalone fat JARs (`Parabellum.jar` and `ParabellumServer.jar`).

---

## Docker Compose Cluster Deployment (Production Topology)

The `docker-compose.yml` package launches:
- **`postgres`** (`postgres:16-alpine`): shared JDBC event journal and snapshot store.
- **`node1`, `node2`, `node3`**: 3 Pekko Cluster nodes (`ParabellumCluster`) running sharded `UserEntity` and `MatchEntity` actors with `keep-majority` Split-Brain Resolver.
- **`node4`** *(optional `scaleout` profile)*: 4th cluster node for live scale-out and shard rebalancing.
- **`load-balancer`** (`nginx:1.27-alpine`): single entry point on **`http://127.0.0.1:8080`** load-balancing both HTTP REST requests and upgraded WebSocket streams (`/events` and `/matches/{id}/play`) with passive failover.

### Start the Cluster

```bash
docker compose up --build -d
```

Verify cluster health and membership through the load balancer:

```bash
curl http://127.0.0.1:8080/health
curl http://127.0.0.1:8080/cluster/status
```

Connect any number of desktop clients (`sbt client/run`) to **`127.0.0.1:8080`**:
1. Choose **Play online**, enter `127.0.0.1:8080`, register/log in with a username (`3–32` chars: `a-z`, `0-9`, `-`, `_`) and password (`8–128` chars).
2. Add friends, exchange direct messages, or send match invitations from the online lobby.
3. Click **Create and join** (2–4 players, 1–10 soldiers per team) or **Join** an existing match ID.

### Tear Down

```bash
docker compose --profile scaleout down -v
```

---

## Fault-Tolerance & Scalability Demonstrations

With `docker compose up -d` running, execute the automated reproduction scripts in `demo/`:

1. **Scale-Out & Dynamic Shard Rebalancing (3 -> 4 nodes)**
   - Windows (PowerShell): `.\demo\demo-scale-out.ps1`
   - Creates sharded matches via the load balancer, boots `node4` (`--profile scaleout`), and shows live shard placement across all 4 nodes.
2. **Hard Node Crash & Per-Turn Event-Sourced Recovery**
   - Windows (PowerShell): `.\demo\demo-crash-recovery.ps1`
   - Plays Turn 1 over WebSocket, identifies the container hosting the `MatchEntity`, kills it with `docker kill`, and verifies automatic entity migration and Turn 2 continuation from PostgreSQL with zero turn loss.
3. **Network Partition & Split-Brain Resolution (`keep-majority`)**
   - Windows (PowerShell): `.\demo\demo-network-partition.ps1`
   - Isolates `parabellum-node3` via `docker network disconnect`, verifies that the 2-node majority downs the unreachable minority while the isolated minority self-terminates to preserve single-writer consistency, and heals the network.

On Linux/macOS, run `bash demo/run-all-demos.sh` to execute all three demonstrations sequentially.

---

## Key Environment Variables (`server`)

| Variable | Default (Dev) | Description |
| :--- | :--- | :--- |
| `CLUSTER_HOST` / `CLUSTER_PORT` | `127.0.0.1` / `2551..` | Canonical Pekko Artery address advertised to the cluster. |
| `CLUSTER_BIND_HOST` | *(same as canonical)* | Local network interface bound by Artery (`0.0.0.0` in Docker). |
| `CLUSTER_SEEDS` | `127.0.0.1:2551,2552` | Comma-separated Pekko seed node URIs. |
| `SBR_STABLE_AFTER` | `7s` | Unreachability window before Split-Brain Resolver acts. |
| `HTTP_HOST` / `HTTP_PORT` | `127.0.0.1` / `8080` | Bind address and port of the HTTP/WebSocket gateway. |
| `DB_PROFILE` / `DB_DRIVER` | H2 file profile | Slick JDBC profile and driver (`PostgresProfile$` in prod). |
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | `./data/parabellum` | JDBC connection credentials for event journal & snapshots. |
| `TOKEN_SECRET` | *(dev-only fallback)* | Shared HMAC-SHA256 secret used by all nodes to sign/verify JWTs. |
