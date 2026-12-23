# Team Chat

A real-time team chat: workspaces, public and private channels, direct messages, live delivery,
typing indicators, online status, unread counts, attachments and search.

The focus is delivery guarantees that hold across two app instances: a confirmed message is never
lost, never duplicated and appears in the same order for everyone, and a client that drops its
connection catches up on exactly what it missed. See [the architecture](docs/architecture/ARCHITECTURE.md).

**Status:** in development. Step 1 of 8 (skeleton: sign-up, sign-in, sessions, CI) is done.

## Stack

Java 21 · Spring Boot · Spring Security · PostgreSQL · Flyway · Redis · WebSocket ·
React · TypeScript · Tailwind CSS · Docker Compose · Testcontainers · GitHub Actions

## Run locally

Requires Java 21, Node 26 and Docker.

```bash
docker compose -f infrastructure/compose.local.yaml up -d   # PostgreSQL and Redis
cd backend && ./mvnw spring-boot:run                          # API on http://localhost:8080
cd frontend && npm install && npm run dev                     # app on http://localhost:5173
```

## Tests

```bash
cd backend && ./mvnw verify    # unit, integration (Testcontainers) and architecture tests
```
