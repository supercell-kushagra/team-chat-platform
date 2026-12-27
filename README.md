# Team Chat

**[Try the live demo](https://chat.kushagrarawat.dev/demo)**: one click, no account. You get a private sample workspace that is
deleted after 24 hours.

A real-time team chat: workspaces, public and private channels, direct messages, live delivery,
typing indicators, online status, unread counts, attachments and search.

The focus is delivery guarantees that hold across two app instances: a confirmed message is never
lost, never duplicated and appears in the same order for everyone, and a client that drops its
connection catches up on exactly what it missed. See [the architecture](docs/architecture/ARCHITECTURE.md).

**Status:** in development. Steps 1–7 of 8 are done: accounts and sessions; workspaces, invite links, public
and private channels, direct messages, and sending, editing and deleting messages with gapless numbering and
duplicate protection; live delivery over WebSocket with gap detection, catch-up after a disconnect and
automatic reconnect; two app instances connected through Redis pub/sub, with failover; unread counts, typing
indicators, online status, and rate limits shared by both instances; image and PDF attachments in an
S3-compatible store with short-lived download links; and full-text search. There is a
public demo: a private sample workspace for each visitor, with teammates who type and answer. It works on phones
too. Prometheus and a Grafana dashboard show connections, messages, delivery times and errors of both
instances. A [load test](load/README.md) with k6 has run against the server
([results](#load-test)). Every push to `main` that passes the tests is deployed to a server
([runbook](docs/engineering/DEPLOYMENT.md)).

## Stack

Java 21 · Spring Boot · Spring Security · PostgreSQL · Flyway · Redis · WebSocket · Garage (S3) ·
Prometheus · Grafana · React · TypeScript · Tailwind CSS · Docker Compose · Testcontainers · GitHub Actions

## Run locally

Requires Java 21, Node 26 and Docker.

```bash
docker compose -f infrastructure/compose.local.yaml up -d   # PostgreSQL, Redis, file store
cd backend && ./mvnw spring-boot:run                          # API on http://localhost:8080
cd frontend && npm install && npm run dev                     # app on http://localhost:5173
```

## Run two instances locally

The production stack (two app instances behind Caddy) on http://localhost:8088, and a check that stops
each instance in turn while two people chat, then verifies that no confirmed message was lost,
repeated or misnumbered:

```bash
docker compose --env-file infrastructure/.env.stack \
  -f infrastructure/compose.prod.yaml -f infrastructure/compose.stack.yaml up -d --build --wait
node infrastructure/failover-check.mjs
```

## Load test

Measured on 2026-12-27 against the live site: one server with 4 ARM cores and 8 GB of memory, which also runs another project.
[k6](load/README.md) ran on a laptop and reached it over the internet. 200 people in 10 teams, each with 5 open connections, wrote to
their team about every 5 seconds, for 3 minutes after a ramp of one minute.

| | Result |
|---|---|
| Connections | 1000 opened, 0 lost |
| Messages | 8381 sent (40 per second), 0 refused or failed |
| Pushed to connections | 798,445 copies, 0 missing |
| CPU of the server | about a third busy |

| Time | p50 | p95 | p99 |
|---|---|---|---|
| Sending until confirmed, seen from the laptop | 165 ms | 206 ms | 629 ms |
| Sending until received on a connection, seen from the laptop | 164 ms | 202 ms | 414 ms |
| Handling a send, in the app | 10 ms | 20 ms | 31 ms |
| Commit until written to a connection on the other instance, in the app | 2 ms | 8 ms | 15 ms |

About 150 ms of the first two rows is one round trip between the laptop and the server.

Earlier runs found two problems that no other test had shown:

- **The server's CPU was 87 % busy, mostly in the two proxies**, although their memory limits were never exceeded. Each open
  connection holds 64 KB in them, which left so little room that Go's garbage collector ran without a break. Twice the memory
  brought the server down to about 35 %.
- **1 of 8389 sends failed with a 502.** The proxy kept unused connections to the apps longer than the apps did, and sent a request on one that
  was just closing. It now lets go first.

![The dashboard during the load test](docs/images/load-test-dashboard.png)

## Tests

```bash
cd backend && ./mvnw verify    # unit, integration (Testcontainers), real-server WebSocket and architecture tests
cd frontend && npm test        # the client's ordering, sending and catch-up rules, the conversation screen and the demo
```
