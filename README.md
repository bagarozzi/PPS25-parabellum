# Distributed Parabellum

Online multiplayer evolution of [PPS25-Parabellum](https://github.com/bagarozzi/PPS25-parabellum) for the **Distributed Systems** course (a.y. 2025–2026, University of Bologna).

Players control teams of soldiers and shoot via mathematical trajectory functions (e.g. `sin(x) * 3`), with 2–4 player matches coordinated by a fault-tolerant, server-authoritative **Apache Pekko** cluster.

## Modules

| Module | Role |
| :--- | :--- |
| `core` | Headless game engine (`MatchEngine`, `GameState`, `TeamManager`, Prolog map checker, `fastparse` math parser), `GameSnapshot`, and JSON `protocol`. |
| `client` | ScalaFX desktop UI (home menu, friends & direct chat, match invitations, lobby, in-game chat) and `LocalSession` / `RemoteSession` (with automatic WebSocket reconnection). |
| `server` | Apache Pekko Cluster backend (`ServerMain`, `ClusterNode`, `MatchEntity`, `UserEntity`, `UpdatesHub`, `Auth`, `Gateway`): Cluster Sharding, per-turn JDBC event sourcing (H2 / PostgreSQL), Distributed PubSub, Split-Brain Resolver (`keep-majority`), JWT + PBKDF2 security. |

## Local Development

Requires **JDK 21+** and **sbt 2.0+**.

- `sbt test` — runs unit, route, event-sourcing, and 3-node cluster failover tests across all modules.
- `sbt server/run` — starts a 2-node local cluster (`127.0.0.1:8080` and `:8081`) using a local H2 journal (`data/`). Pass ports for more nodes: `sbt "server/run 2551 2552 2553"`.
- `sbt client/run` — launches the ScalaFX desktop client.
- `sbt client/assembly` / `sbt server/assembly` — builds standalone fat JARs (`Parabellum.jar` / `ParabellumServer.jar`).

## Docker Compose Deployment

`docker-compose.yml` starts PostgreSQL (`postgres:16-alpine`), 3 Pekko Cluster nodes (`node1`–`node3`, plus optional `node4` via `--profile scaleout`), and an Nginx HTTP/WebSocket load balancer on **`http://127.0.0.1:8080`**.

```bash
docker compose up --build -d
curl http://127.0.0.1:8080/health
curl http://127.0.0.1:8080/cluster/status
```

Connect ScalaFX clients (`sbt client/run`) to `127.0.0.1:8080` to register/log in, add friends, chat, send match invites, and play 2–4 player matches.

Tear down:

```bash
docker compose --profile scaleout down -v
```

## Cluster Demonstrations

With `docker compose up -d` running, reproduce scale-out, crash recovery, and network partition handling:

- **Windows (PowerShell):**
  - All scenarios: `.\demo\demo.ps1`
  - Single scenario: `.\demo\demo.ps1 -Scenario scale-out` | `crash-recovery` | `network-partition`
- **Linux / macOS:**
  - `bash demo/demo.sh` (or pass `scale-out`, `crash-recovery`, `network-partition`)

## Main Server Environment Variables

| Variable | Default (Dev) | Purpose |
| :--- | :--- | :--- |
| `CLUSTER_HOST` / `CLUSTER_PORT` | `127.0.0.1` / `2551..` | Canonical Pekko Artery address. |
| `CLUSTER_SEEDS` | `127.0.0.1:2551,2552` | Comma-separated seed node URIs. |
| `SBR_STABLE_AFTER` | `7s` | Split-Brain Resolver unreachability window. |
| `HTTP_HOST` / `HTTP_PORT` | `127.0.0.1` / `8080` | HTTP/WebSocket gateway bind address. |
| `DB_PROFILE` / `DB_DRIVER` / `DB_URL` / `DB_USER` / `DB_PASSWORD` | H2 file (`./data/parabellum`) | Slick JDBC journal & snapshot store (`PostgresProfile$` in Docker). |
| `TOKEN_SECRET` | *(dev fallback)* | Shared HMAC-SHA256 JWT signing key across nodes. |
