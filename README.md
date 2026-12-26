# Team Chat

**[Try the live demo](https://chat.kushagrarawat.dev/demo)**: one click, no account. You get a private sample workspace that is
deleted after 24 hours.

A real-time team chat: workspaces, public and private channels, direct messages, live delivery,
typing indicators, online status, unread counts, attachments and search.

The focus is delivery guarantees that hold across two app instances: a confirmed message is never
lost, never duplicated and appears in the same order for everyone, and a client that drops its
connection catches up on exactly what it missed. See [the architecture](docs/architecture/ARCHITECTURE.md).

**Status:** in development. Steps 1–6 of 8 are done: accounts and sessions; workspaces, invite links, public
and private channels, direct messages, and sending, editing and deleting messages with gapless numbering and
duplicate protection; live delivery over WebSocket with gap detection, catch-up after a disconnect and
automatic reconnect; two app instances connected through Redis pub/sub, with failover; unread counts, typing
indicators, online status, and rate limits shared by both instances; image and PDF attachments in an
S3-compatible store with short-lived download links; and full-text search. Of step 7, the public demo is
done: a private sample workspace for each visitor, with teammates who type and answer. It works on phones
too. Prometheus and a Grafana dashboard show connections, messages, delivery times and errors of both
instances. A [load test](load/README.md) with k6 is ready to run against the server. Every push to `main` that passes the tests is deployed to a server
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

## Tests

```bash
cd backend && ./mvnw verify    # unit, integration (Testcontainers), real-server WebSocket and architecture tests
cd frontend && npm test        # the client's ordering, sending and catch-up rules, the conversation screen and the demo
```
