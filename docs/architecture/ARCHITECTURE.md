# Architecture: Team Chat Platform

**Status:** Approved (2026-12-23).
**Scope:** The high-level architecture: modules, data model outline, the message path, real-time delivery across two instances, presence, rate limiting, attachments, security, deployment and testing. Exact table columns, API contracts and frame formats are fixed in the slice that builds them and recorded in the handbook.
**Product requirements:** [PRD.md](../product/PRD.md) (approved 2026-12-23). Section references like "PRD 5.3" point there.

---

## 1. Context

A real-time team chat: workspaces, public and private channels, one-to-one direct messages, live delivery, typing indicators, online status, unread counts, attachments and search.

The hard parts are the delivery guarantees (PRD 5):

- A message is confirmed only after it is stored, and stored at most once even when the client retries.
- Each conversation has one order, the same for everyone, with no gaps.
- A client that misses live events, for any reason, finds out and fetches exactly what it missed.
- Users connected to different app instances see each other's messages live.
- Removing someone's access takes effect on live connections too, not only on the next request.

The central design idea is: **PostgreSQL holds the truth, Redis only carries hints.** Every live event is a "something changed, here it is" hint. If a hint is lost, the client notices a gap in the change numbers and reads the truth from PostgreSQL. So no guarantee depends on Redis delivering anything.

---

## 2. Architectural style

**Modular monolith**, as in project 1: one Spring Boot application, one PostgreSQL database, packages per module with ArchUnit-enforced dependency rules. The difference is that **two copies of the application run at once**, behind a load balancer, sharing PostgreSQL and Redis.

```
Browser (React SPA)
   │  HTTPS: REST for every command (send, edit, read, upload…)
   │  WebSocket /ws: server → client push only (plus heartbeat and typing)
   ▼
edge Caddy (HTTPS, shared with project 1)
   ▼
web: Caddy + built SPA ── /api, /ws ──▶ load-balanced across ─┬─▶ app-1 ─┐
                                                              └─▶ app-2 ─┤
                                                                         │
           ┌──────────────────────────────┬─────────────────┬────────────┘
           ▼                              ▼                 ▼
   PostgreSQL (source of truth)   Redis (pub/sub,     S3-compatible store
   messages, members, sessions,   presence, rate      (attachments)
   read positions, search index   limits; nothing
                                  that must survive)
   Prometheus scrapes app-1 and app-2 ──▶ Grafana dashboard
```

Why not microservices: same reason as project 1. One developer, one database, invariants protected by single transactions. Running two instances already shows horizontal scaling, which is what a service split would be claimed to give.

---

## 3. Modules

| Module | Owns (tables / Redis keys) | Responsibility |
|---|---|---|
| `identity` | `app_user`, Spring Session tables | Sign-up, sign-in, sessions, password hashing |
| `workspace` | `workspace`, `workspace_member`, `invite` | Workspaces, roles, invite links, removing members |
| `conversation` | `conversation`, `conversation_member` | Channels and DMs, membership, archive, read positions, unread counts |
| `messaging` | `message` | Send, edit, delete, numbering, de-duplication, history, catch-up, search |
| `attachment` | `attachment`, the object store bucket | Upload checks, storage, download links, clean-up |
| `realtime` | Redis channel `chat:events`, `presence:*` keys | WebSocket endpoint, connection registry, Redis bridge, presence, typing |
| `demo` | `demo_workspace`, `demo_person`, `demo_event` | Demo workspaces, sample teammates' scripted activity, 24-hour clean-up |
| `common` | (none) | Rate limiter (Redis), security config, metrics, clock, IDs |

Rules, as in project 1:

- Each table has one owning module. Other modules call its `api` package and refer to rows by ID only.
- `realtime` depends on nothing business-related. Business modules publish events through a small `LiveEvents` interface in `realtime.api`, so the business code never touches WebSockets or Redis directly.
- `messaging` asks `conversation.api` for membership and recipients. It never queries `conversation_member` itself.
- ArchUnit tests enforce the dependencies between modules: only `api` packages are used from outside, there are no cycles, and `realtime` depends on no business module. They can't see table names inside SQL, so which module may query a table is a rule kept by review.

---

## 4. Data model outline

Primary keys are UUIDs generated in the application (as in project 1).

```
app_user            id, email (unique, case-insensitive), display_name, password_hash, is_demo
workspace           id, name, owner_id, is_demo, created_at
workspace_member    (workspace_id, user_id) PK, role OWNER|MEMBER
invite              id, workspace_id, token_hash, expires_at, revoked_at
conversation        id, workspace_id, kind CHANNEL|DM, name, is_private, archived_at,
                    last_message_seq, last_change_seq,          ← the two counters (§5)
                    dm_user_low, dm_user_high                   ← unique per workspace, DMs only
conversation_member (conversation_id, user_id) PK, last_read_seq
message             id, conversation_id, seq, change_seq, sender_id, client_message_id,
                    body, edited_at, deleted_at, created_at, search_vector
                    UNIQUE (conversation_id, seq)
                    UNIQUE (sender_id, client_message_id)
                    UNIQUE (conversation_id, change_seq)
attachment          id, uploader_id, conversation_id, message_id (null until sent),
                    object_key, file_name, content_type, size_bytes,
                    position, created_at, removed_at
demo_workspace      workspace_id PK, ends_at, answers, join_token_hash, joined_at
demo_person         user_id PK, workspace_id, person         ← who plays the visitor and each teammate
demo_event          id, workspace_id, due_at, user_id, conversation_id, body (null: "is typing")
```

Added while building step 2 (V3–V5): `workspace_member.joined_at`; `invite.created_by`, `created_at`;
`conversation.is_default` (marks `#general`: one per workspace, can't be left or archived),
`created_by`, `created_at`; `conversation_member.joined_at`. A unique partial index allows one
`OWNER` row per workspace. Added in step 6 (V6, V7): `attachment.file_name` (shown, and used as the
download's name), `position` (order within the message; at most 4), `removed_at` (waiting for the
clean-up); `message.search_vector`. V8 adds
`attachment.workspace_id`, and lets `message.body` be empty (not null) when the message has files. V9 adds
the three `demo_` tables (step 7).

Notes:

- Invite tokens are stored only as a hash, so a database leak doesn't leak working invite links.
- A DM is found by its two users sorted by ID (`dm_user_low`, `dm_user_high`). Opening a DM twice is `INSERT … ON CONFLICT DO NOTHING` followed by a read, so two clicks at once still create one conversation.
- `search_vector` is a generated column, `to_tsvector('simple', body)`, with a GIN index. The `simple` configuration doesn't apply English word stemming, which suits messages that mix Hindi and English.
- A deleted message keeps its row (and its numbers) but its `body` is set to null, which also empties `search_vector`.

---

## 5. Numbering: one order, no gaps, no duplicates

Each conversation keeps two counters on its own row:

- `last_message_seq`: numbers **messages**: 1, 2, 3… Display order. Gapless (PRD 5.3).
- `last_change_seq`: numbers **every change**: new message, edit, delete. The catch-up cursor (PRD 5.5).

They differ because an edit or delete changes an old message without creating a new one. Display order uses `seq`. Catch-up uses `change_seq`: "give me every change after 41" returns new messages, edits and deletes in one ordered list.

### Sending a message: one transaction

```
1. SELECT … FROM conversation WHERE id = ? FOR UPDATE      ← lock the conversation row
2. existing = message WHERE sender_id = ? AND client_message_id = ?
   if found → return it (a retry: nothing new happens)
   if the channel is archived → 409
3. UPDATE conversation SET last_message_seq = last_message_seq + 1,
                           last_change_seq  = last_change_seq  + 1
4. INSERT message (seq, change_seq, …)
5. UPDATE conversation_member SET last_read_seq = new seq  ← for the sender only (own messages never unread)
6. recipients = member IDs of this conversation
COMMIT → then publish the live event (§6)
```

Why this works:

- **Gapless:** the counters change inside the same transaction as the insert. If anything fails, everything rolls back, the counters included. A PostgreSQL `SEQUENCE` is not used because it never rolls back and would leave gaps.
- **Ordered:** the row lock queues concurrent senders in one conversation, so each gets the next number in turn. Different conversations don't block each other.
- **No duplicates:** the retry check (step 2) happens while holding the lock. So two copies of the same request arriving at once are handled one after the other, and the second finds the first. The unique constraint on `(sender_id, client_message_id)` is the database backstop, as the CHECK constraints were in project 1.
- **Cost:** one row per conversation is a hot spot. Sends into one channel are serialised. That is acceptable at chat speeds (people type slowly) and is measured in the load test (§13). If one channel ever became extremely busy, the next step would be numbering in batches. It won't be built without a measured need.
- **The retry check comes before the archive check.** If a message was stored, its answer was lost and the channel was then archived, the retry must still say "stored": everyone can read that message.

Edit and delete take the same lock and bump only `last_change_seq`.

**Who may change a message (D29).** Only the sender can edit, and not in an archived channel. The sender can delete, and in a channel the workspace owner can too, both also when it is archived. Files count against the workspace's storage until their message is deleted (§10), so otherwise the files of an archived channel or of a removed member would take up space for ever. In a direct message only the sender can delete.

**Lock order (D17).** Sending, editing and deleting a message take the conversation row lock before any
other row lock. A send also takes a shared lock on the sender's membership row (so a removal can't
complete mid-send) and later updates that row (read position). If the conversation lock were skipped,
two sends by one user would deadlock: one holding the counter row and waiting for the membership row,
the other holding a shared lock on the membership row and waiting for the counter row. The step 2
"remove the lock" drill produced exactly that. With the conversation lock first, writers queue in one
place.

Other writes don't need that lock. Marking as read and leaving change only the member's own row.
Removing someone from the workspace deletes their workspace membership, then their conversation
memberships. Joining a conversation takes a shared lock on the workspace membership first, so it can't overlap with a
removal.

**Joining waits for a send in progress.** Joining a channel marks everything before as read, so it reads
the newest message number and inserts the member in one statement, with `FOR KEY SHARE` on the
conversation row. That waits for a send holding the row and then sees its number. Without it, someone
joining during a send started with that message as unread.

**Plain SQL (D15).** The statements that matter here, `SELECT … FOR UPDATE`, `FOR SHARE`,
`UPDATE … RETURNING`, `INSERT … ON CONFLICT DO NOTHING` and keyset pagination, are all SQL that JPA
would only wrap in native queries. Writing them directly with `JdbcClient` keeps every statement
visible and explainable. Both share Spring's transaction, so they mix safely.

**Module events (D16).** Creating a workspace must create `#general`; joining must add the member to
it; removal must remove them from every conversation. The workspace module publishes
`WorkspaceCreated`, `MemberJoined` and `MemberRemoved` (in `workspace.api`); the conversation
module listens. Listeners run synchronously inside the publisher's transaction (enforced with
`Propagation.MANDATORY`), so both sides commit or roll back together, and the dependency runs one
way only: conversation → workspace.

---

## 6. Real-time delivery

### Commands over REST, pushes over WebSocket (decision D4)

Everything a user *does* (send, edit, delete, mark read, upload) is a normal HTTPS request. It gets the same session, CSRF protection, validation, rate limiting and tests as any REST API. The response is the confirmation.

The WebSocket carries only:

- server → client: live events
- client → server: heartbeats and "I'm typing"

This keeps every write on one well-tested path, and makes the WebSocket simple enough to explain end to end. That is why **plain WebSocket** (Spring's `WebSocketHandler`, our own small JSON frames) was chosen over STOMP. STOMP adds subscriptions and its own broker. With two instances, its simple in-memory broker can't see the other instance, so we'd need an external broker relay or a custom bridge anyway.

### One connection per tab, all of a workspace

A tab opens one WebSocket for the workspace it's showing. It receives events for every conversation the user belongs to there, because the sidebar's unread counts need them. There's no per-channel subscription to manage.

### The path of one message

```
app-1                                  Redis                      app-2
POST /messages → transaction (§5) → COMMIT
afterCommit: PUBLISH chat:events {recipients:[…], frame} ─────▶ both instances receive it
                                                                 │
each instance: for each recipient with a connection on THIS instance → send the frame
```

- **Every instance subscribes to one Redis channel** and drops events for users it has no connections for. That is simple and correct, and with two instances the waste is negligible. With many instances, the next step would be one Redis channel per workspace, subscribed only by instances holding a connection for it.
- **The event carries its recipient list**, computed in the sending transaction. Instances don't need to cache memberships. A removed member is simply not in the next event's list (PRD 5.4).
- **Publishing happens after commit**, never inside the transaction. A transaction that rolls back never announces anything.
- **Redis pub/sub is fire-and-forget**: an instance that isn't listening at that moment misses the event. That's acceptable because of the next section. It's also the answer to "why not Kafka?": PostgreSQL already keeps the ordered log (`change_seq`), so a second durable log would add nothing.

### Missed events are always detected (PRD 5.5)

The client keeps, per open conversation, the last `change_seq` it applied.

- **Gap:** an event arrives with `change_seq` higher than last + 1 → if the missing numbers haven't arrived within a short grace period (1 s), the client calls `GET /conversations/{id}/messages/changes?after=last` and applies the result. The grace period exists because events can overtake each other (they are sent on separate threads, and with two instances through Redis), and most gaps fill themselves.
- **Duplicate or old:** `change_seq` ≤ last → ignored. This makes delivery "at least once" on the wire and "exactly once" on screen (PRD 5.2).
- **What is shown is separate from the cursor.** Every message received, from any source, is shown at once in its newest known version (a copy with a lower `change_seq` never replaces one with a higher), if its page is loaded. A change to an older message waits for "load older": shown alone it would stand above a hole, and loading older messages would go on from there and skip everything in between. Only the cursor waits for contiguous numbers. A catch-up result moves the cursor to the server's `lastChangeSeq`, not by counting rows: a message changed twice comes back once, so some change numbers have no row.
- **Reconnect (D18):** the client opens the WebSocket and fetches changes only after the server's `ready` frame. The server sends `ready` after it has registered the connection, so every event committed after the fetch's snapshot is delivered live. Fetching on the socket's "open" instead races: the handshake completes before registration, and an event committed in between would be missed both ways. Events arriving during the fetch are shown and kept until the cursor catches up.
- **Consistent snapshots:** a history page and catch-up each read `last_change_seq` and the rows in one `REPEATABLE READ` transaction, so the cursor they return matches the rows exactly.
- **No answer:** every request has a time limit (15 s, for an upload 120 s). A load or catch-up that got no answer is tried again after 5 s.
- **Away too long:** more than 500 changes → the server says so, and the client reloads the latest page.
- **Instance lost Redis:** when an instance's Redis subscription reconnects, it sends a `resync` frame to all its clients. They run the reconnect catch-up for their open conversation and refresh the sidebar, each after a random delay of up to 2 s, because a Redis restart tells every tab at the same moment. The frame is sent on every confirmed subscription, after subscribing, for the same reason as `ready` (D18).
- **Redis down when an instance starts:** it starts anyway, serves requests, and keeps trying to subscribe every 2 s (D20).
- **Publish failed:** the message is committed and confirmed anyway. Others pick it up at their next event (gap detected), reconnect or resync. A metric counts failed publishes.

History pages use **keyset pagination**: `WHERE seq < :before ORDER BY seq DESC LIMIT 50`, never `OFFSET`. That stays fast however deep you scroll, and new messages arriving don't shift the pages.

### Sending from the browser (PRD 5.2, 5.7)

Each conversation has a queue in the browser. It sends one message at a time, in the order they were written; the next one leaves when the one before it is stored or has failed. The server numbers messages in the order they reach it, so sending everything typed offline at once would store it in any order.

- Without an answer, the same message with the same client ID is sent again every 3 s, and at once when the connection is back.
- One minute after it was written it shows as failed, whatever its request is doing, and the user decides.
- The queues belong to the workspace page, so opening another conversation doesn't stop them. Closing the tab or leaving the workspace drops what wasn't sent yet.

### Frames and endpoint (step 3, D14)

`GET /ws?workspaceId=…`: same-origin only (403), signed in (401), a valid workspace ID (400), workspace member (404), else upgraded. Frames are JSON text, `{"type": …, "data": …}`:

| Type | Data | Meaning |
|---|---|---|
| `ready` | none | The connection is registered; fetch what was missed now (D18) |
| `message` | the message, as REST returns it, with `seq` and `changeSeq` | A message was sent, edited or deleted |
| `workspace.removed` | `{workspaceId}` | You were removed; leave the workspace |
| `resync` | none | This instance's Redis subscription was interrupted; catch up |
| `ping` | none | Answer with `heartbeat` (§8) |
| `presence` | `{userId, online}` | A member came online or went offline |
| `typing` | `{conversationId, userId}` | Hide after 5 s |
| `read.updated` | `{conversationId, lastReadSeq}` | You read up to here, perhaps in another tab |

The client sends only `heartbeat` (the answer to `ping`) and `typing` with `{conversationId}`; anything else is ignored. Close codes: 1012 on shutdown (reconnect), 4408 when pings go unanswered (reconnect), 4401 when the sign-in session has ended (don't reconnect), 1011 when a write failed or took too long (reconnect; see slow clients). Each instance re-checks its connections' sessions every minute, which covers both sign-out and expiry.

Live events are sent after commit on virtual threads, not on the request thread, so the sender's response never waits for other people's sockets.

### Slow clients

A client that stops reading, for example on a laptop that has just gone to sleep, first fills the network buffers. From then on a write to it blocks. Nobody else may notice:

- **Nothing waits for a client.** Every frame and every close has its own virtual thread, so an event reaches each of its recipients independently. Spring's `ConcurrentWebSocketSessionDecorator` lets one thread at a time write to a connection; the others leave their frames in its buffer and are done. Frames can overtake each other, as events always could. Change numbers put messages right, and read positions only ever move forward.
- **Two limits:** a write that takes longer than 5 s, or more than 512 KB waiting, ends the connection. The client reconnects and catches up like anyone else. The 5 s are set on Tomcat's session too, because the decorator looks at the time only when the next frame comes, and Tomcat alone would wait 20 s.

Measured on the developer's laptop with one instance, the longest a healthy client had to wait for a frame: about 20 s with one stuck client before this design (step 3 sent to one recipient after another), and 30 ms with it; 137 ms with 200 stuck clients.

**Known limit:** on Java 21 a blocked write also holds one of the JVM's at most 256 carrier threads. When more clients than that get stuck within the same 5 s on one instance, everyone waits until the limit has cut them off (measured with 300: 5 s). Java 24 removed the cause (JEP 491).

### Two instances and failover (PRD 5.6)

- The project's web Caddy load-balances `/api` and `/ws` across `app-1` and `app-2` (fewest open connections first) with health checks on `/actuator/health/readiness`. Not `/actuator/health`: that includes Redis, so a Redis outage would take both instances out of service (D21). No sticky sessions are needed: sessions are in PostgreSQL and every instance can serve every user.
- Stopping an instance: graceful shutdown finishes in-flight requests and closes WebSockets with code 1012 ("service restart").
- Clients reconnect with exponential backoff and jitter (1 s, doubling, up to 30 s, randomised), land on the other instance, and catch up.

---

## 7. Read positions and unread counts

- `last_read_seq` per member and conversation. Marking read is `UPDATE … SET last_read_seq = :seq WHERE … AND last_read_seq < :seq`. Two tabs sending read marks out of order can never move it backwards, and the number of changed rows says whether it moved at all.
- Unread count = messages after `last_read_seq`, not deleted, not sent by you. It's computed when the sidebar loads (indexed, capped at "99+"), in the same `REPEATABLE READ` snapshot as `last_message_seq`. The client then adds live messages numbered above that, so none is counted twice, and reloads the sidebar if a number stays missing. The conversation module asks for the counts through its own `UnreadCounts` interface, which messaging implements, so the dependency still runs one way.
- If the position moved, marking read publishes a `read.updated` event to the same user's tabs (PRD 3.7).

---

## 8. Presence and typing (Redis only)

### Online status

- The server pings each tab every 20 seconds and the tab answers with a heartbeat (D22: browsers slow timers in hidden tabs to about one a minute, but not answers to messages). The instance then records `presence:{workspaceId}` → user, now, in a sorted set. A tab that answers nothing for 60 seconds is closed (4408); a client that hears no ping for 50 seconds reconnects.
- **Online** = heartbeat in the last 60 seconds. Multiple tabs, on either instance, simply keep the same entry fresh.
- **Who announces "came online"?** Recording a heartbeat is a small Lua script that also reports whether the user was offline until then. Redis runs scripts one at a time, so several tabs at once still produce one announcement.
- **Who announces "went offline"?** Each instance sweeps every 15 seconds with a script that removes the entries older than 60 seconds and returns them. Only the instance whose script removed an entry publishes "offline". Finding and removing in one step also means a heartbeat can't slip in between and be removed (D23).
- `GET /api/workspaces/{id}/presence` lists who is online, checked against current membership.
- So "offline" shows 60–75 seconds after the last tab closes, which is within the PRD's range (question 6).

### Typing

- The client sends "typing" at most once every 3 seconds while keys are pressed. The instance publishes it to the conversation's members. Clients hide it after 5 seconds without another one. It is never stored.
- Recipients are read from membership each time, and only if the typer may write there. The planned in-memory cache was dropped (D24): with typing limited to one per second per connection the read is cheap, and a cache would show typing to a removed member for a few seconds.

Redis runs without persistence. A Redis restart loses only presence (rebuilt by the next heartbeats) and rate-limit counters (they start fresh).

---

## 9. Rate limiting

- **Token bucket per user and action, in Redis**, run as one Lua script, so the read-check-update is atomic and both instances share the bucket. Example: the send bucket holds 10 tokens and refills 1 per second. A burst of 10 is allowed, then one per second.
- The script returns "allowed" or "retry after N ms". The API returns `429` with a `Retry-After` header.
- Why Redis and not in memory: with two instances, per-instance counters let a user send twice the limit by alternating instances. Drill in PRD 7 proves it.
- Why a token bucket and not a fixed window: a fixed window ("10 per clock minute") lets 20 through around a window boundary. The bucket has no boundary.
- **Per user:** 10 messages or edits per 10 seconds, 10 uploads and 30 searches per minute, 20 new channels per hour, 3 new workspaces and 20 invite links per day.
- **Before sign-in** there is no user to count, so limits go by IP address: 5 sign-ins per minute per email and address, 30 per minute per address, 10 new accounts per hour per address. An IPv6 address counts as its /64 network. The address comes from the edge proxy, which discards whatever `X-Forwarded-For` the client sent. Emails and addresses are hashed before they reach Redis.
- **If Redis is down:** messages are not blocked (PRD 5.1: sending must still work). Each instance falls back to an in-memory bucket, so limits are looser but still present, and a metric counts the fallbacks. Sign-in attempts use the same fallback.

---

## 10. Attachments

- **Upload goes through the app** (PRD 3.8, amended): `POST /api/conversations/{id}/attachments` with the file. The app checks size and reads the first bytes to confirm the real type (PNG, JPEG, WebP, GIF, PDF), and only then streams it to the object store. Presigned uploads were considered and rejected: the file would be stored before its bytes could be checked. At 5 MB per file the extra traffic through the app is acceptable.
- **Download is a presigned GET URL**, valid for 5 minutes, issued only after a membership check. The browser fetches the file directly from the object store, through a path on the same site (the web Caddy routes `/files/*` to the store and keeps the `Host` header, so the signature still matches). The bucket is named `files`, so the public path is exactly the signed path and nothing has to be rewritten. `GET /api/attachments/{id}` checks membership and redirects to a fresh link, so `<img src>` works and no page holds a link that can expire.
- **Row first, then the file, not in one transaction.** A crash in between leaves an unsent upload, which the clean-up removes. The other order would leave a file nothing knows about.
- **Sending attaches the files in the send transaction.** If one can't be used, nothing is stored and no number is used.
- **Archived channels** refuse uploads (409), as they refuse messages.
- **Taking a file out of a message** gives the upload back at once: `DELETE /api/attachments/{id}`, only for the caller's own unsent upload (404 otherwise). Leaving the conversation with a message unsent does the same.
- An upload is attached to a message when the message is sent. Uploads not attached within 1 hour, and files of deleted messages, are removed by a scheduled clean-up. It first marks them removed and commits, which stops them being sent or opened, and only then deletes files. Every step can be repeated.
- **The clean-up runs every minute**, because files waiting for it still count against the workspace's storage. If the store refuses to delete a file, the clean-up logs that, goes on with the next one and tries again on the next run, so one bad file can't stop the rest. It stops only when the store doesn't answer at all.
- **Object store: Garage**, self-hosted in Docker and used only through the AWS SDK's S3 client. The same code would work with AWS S3 by changing the endpoint and keys. Compared on 2026-12-24, on ARM, each with a 128 MB limit: Garage 2.6.0 idled at 7 MB and used about 10 MB while storing 60 files of 5 MB, 8 at a time. SeaweedFS 4.59 (`weed mini`) idled at 101 MB and was killed for lack of memory in the same test. MinIO's repository is archived and it publishes no images.
- **200 MB per workspace** (PRD 3.8). The attachment row reserves the space before the file is stored, and an advisory lock per workspace makes simultaneous uploads take turns at that step, so together they can't go over. Files waiting for the clean-up still count.
- **If the store is down,** only files stop working: uploads answer 503, and chat and readiness are unaffected.

---

## 11. Background jobs on two instances

Both instances run the same scheduled jobs, so each job must be safe when both run it at once:

| Job | Every | Made safe by |
|---|---|---|
| Presence sweep | 15 s | A Lua script that finds and removes old entries in one step: only the instance whose run removed an entry announces it (§8) |
| Demo activity (sample teammates reply and type) | 1 s | Due rows claimed with `SELECT … FOR UPDATE SKIP LOCKED`: each instance takes different rows, none is done twice |
| Demo workspace clean-up (24 h) | 10 min | Same `SKIP LOCKED` claim per demo |
| File clean-up: unsent uploads, files of deleted messages | 1 min | Same `SKIP LOCKED` claim |

`SKIP LOCKED` is new compared with project 1, which used an advisory lock so that only one instance did all the work. Here both instances share the work.

---

## 12. Security

- **Sessions:** Spring Session JDBC, HttpOnly + Secure + SameSite cookie, CSRF on every REST write, session ID changed at sign-in, same response for unknown email and wrong password. All the same as project 1.
- **Passwords:** BCrypt reads at most 72 bytes, so a longer password is refused (400). The check counts bytes, not letters: a Hindi letter is three.
- **WebSocket handshake:** it is a normal HTTP request, so the session cookie authenticates it. Browsers don't apply CSRF tokens to WebSocket handshakes, and a malicious site *can* open a WebSocket to us with the user's cookie ("cross-site WebSocket hijacking"). So the server **accepts the handshake only when the `Origin` header is our own site**. A test proves a foreign origin is refused.
- **Session end:** signing out or expiry doesn't close a WebSocket by itself. Each instance re-checks its connections' sessions every minute and closes those whose session is gone (4401). So another tab that was open at sign-out can receive live events for up to about a minute more. REST requests are refused at once.
- **Authorisation on every path:** history, catch-up, search, attachment links and live events all check current membership. Another workspace's or private channel's resources are 404 (PRD 5.4).
- **Message text is never HTML:** React renders text, and links are built from detected URLs with `rel="noopener noreferrer"`. No `dangerouslySetInnerHTML`. Only `http://` and `https://` addresses become links. One with a user name in it stays text, because `https://bank.example@evil.example` opens the second site. A link is always drawn left to right, on its own: otherwise an invisible character earlier in the message could turn it around, so that it reads as another site.
- **Uploads:** size and real type are checked server-side, files are served with their checked content type, and `Content-Disposition: attachment` is used for PDFs. The web Caddy adds `nosniff` and a sandboxing `Content-Security-Policy` to `/files/*`, passes on only GET, and strips our session cookie before the request reaches the store.
- **Secrets:** server environment and GitHub secrets only, as in project 1.

---

## 13. Observability and load testing

- **Metrics:** Micrometer with a Prometheus endpoint on a management port (8081) that is only reachable inside the project's Docker network. Custom metrics:
  - `chat_ws_connections` (per instance)
  - `chat_messages_sent_total` (counted after the commit; a retry of a stored message doesn't count)
  - `chat_delivery_latency_seconds` (time from commit to frame written, measured on the receiving instance; `origin` says whether the event came from this instance or the other)
  - `chat_redis_publish_failures_total`
  - `chat_rate_limited_total` (by action)
  - `chat_ratelimit_fallback_total`
  - `chat_ws_reconnects_total` (the client says so when it connects)
  - plus Spring's own HTTP, database-pool and JVM metrics.
- **Delivery time** compares two clock readings: the event carries the time of its commit, and the instance that writes the frame looks at its own clock. That is only right because both instances run on one machine. On two machines the difference between their clocks would be part of the result.
- **Readiness is offered on the main port too**, at the address it always had. A load balancer must ask the port that serves the users, since that one can be stuck while the management port still answers.
- **Prometheus** (every 5 s, kept for 7 days or 512 MB) and **Grafana** with the dashboard stored as a file in the repository (`infrastructure/grafana`). Grafana is not public. It's reached through an SSH tunnel, has no accounts, and only shows. Both may use one CPU core at most, so watching can't slow the chat down. A test reads the dashboard file and checks that every metric in it exists.
- **Logs:** one line per request (method, path, status, time, user ID) and one per connection opened or closed. Each request gets an ID, which stands in every line logged for it and goes back in `X-Request-Id`. Never message text, search words or anything else after the `?`. Docker keeps 50 MB per container.
- **Load test (k6):** scripts live in the repository (`load/`) and run from the developer's laptop against the real server. The accounts are created inside the server's private network, so the limits per address stay on for everybody. Results are written into the handbook with the exact setup, so every resume number comes from there (PRD 6.4).

---

## 14. Testing strategy

- **Unit tests** for pure logic: token bucket maths, gap detection rules, unread-count rules.
- **Integration tests** with Testcontainers PostgreSQL and Redis:
  - numbering under concurrency: 50 parallel sends give exactly 1–50
  - duplicate client message ID, sent at the same time
  - catch-up returns exactly the changes after N, edits and deletes included
  - membership checks on every read path
  - rate limit at the boundary
- **WebSocket tests** against a real server on a random port (project 1's Bug 2 lesson):
  - live delivery
  - foreign-origin handshake refused
  - removed member's socket stops receiving
  - slow-client disconnect
- **Two-instance test:** two application contexts in one test, on different ports, sharing the same containers. A message sent through instance A arrives on a socket connected to instance B. The rate limit holds across both.
- **Failure tests:** Redis stopped mid-test (sending still works, live push resumes later); instance stopped (client catches up on the other).
- **Frontend:** unit tests for the event-merging logic (buffer, gap, duplicate, reconnect) and the send queue, which is where client-side bugs would hide, and for finding links; component tests of the conversation screen, and of the whole app for the demo and for small screens.
- Every guarantee in PRD 7 has its "break it" drill recorded in the study guide.

---

## 15. Deployment

```
Internet ──443──▶ edge Caddy (shared, /srv/edge) ── "edge" network ──▶ team-chat-web
team-chat-web: Caddy + SPA; /api and /ws ──▶ app-1, app-2 (load-balanced); /files/* ──▶ object store
internal network: app-1, app-2, postgres, redis, object store, prometheus, grafana
```

- Same server as project 1, own directory `/srv/team-chat`, own Docker network, own PostgreSQL container. Only the edge Caddy publishes ports.
- The edge Caddyfile (kept in project 1's repository) gets a block for `chat.kushagrarawat.dev`. DNS needs one `A` record for `chat` (done by the developer at Porkbun).
- Memory limits (about 3.0 GB in total; 6.2 GB was free on 2026-12-23):

  | Container | Limit |
  |---|---|
  | app-1, app-2 | 768 MB each |
  | PostgreSQL | 384 MB |
  | Prometheus | 256 MB |
  | Grafana | 256 MB |
  | Redis | 128 MB |
  | object store | 128 MB |
  | web | 384 MB |

- **CI/CD** as in project 1: tests on every pull request and every push to `main`; on `main`, ARM images built on an ARM runner and pushed to GitHub Container Registry, deployed over SSH with `deploy.sh <sha>`, then smoke-tested over HTTPS.
- **Deploy without dropping everyone:** `deploy.sh` restarts `app-1`, waits until it is healthy, then restarts `app-2`. Users on each instance reconnect to the other and catch up. This is the failover path (§6) used on every deploy. Old and new versions share the database meanwhile, so every migration must work with the previous version's code.

---

## 16. Deliberately not used

Kafka (PostgreSQL is the ordered log; Redis carries live hints), STOMP and an external message broker, sticky sessions, JWT, Kubernetes, microservices, a separate search engine, and Redis persistence.

---

## 17. Decisions

| # | Decision | Status |
|---|---|---|
| D1 | Modular monolith, run as two instances sharing PostgreSQL and Redis | Approved |
| D2 | PostgreSQL is the source of truth; Redis holds nothing that must survive | Approved |
| D3 | Two counters per conversation, changed under the conversation row lock in the send transaction | Approved |
| D4 | REST for all commands; plain WebSocket only for push, heartbeat and typing | Approved |
| D5 | One Redis pub/sub channel; events carry their recipient list; publish after commit | Approved |
| D6 | Gap detection on `change_seq` plus catch-up endpoint; connect-then-fetch on reconnect | Approved |
| D7 | Presence in a Redis sorted set; atomic `ZADD`/`ZREM` results decide who announces | Approved |
| D8 | Token bucket in Redis via Lua; in-memory fallback when Redis is down | Approved |
| D9 | Uploads through the app (checked before stored); downloads by presigned GET | Approved (amends PRD 3.8) |
| D10 | Scheduled jobs shared across instances with `FOR UPDATE SKIP LOCKED` | Approved |
| D11 | WebSocket handshake accepted only from our own origin | Approved |
| D12 | `simple` text-search configuration for mixed Hindi–English messages | Approved |
| D13 | Garage as the object store (ARM, presigned GET, fits in 128 MB; measured in §10) | Approved (step 6) |
| D14 | Frame formats: decided in step 3 (§6). No state library: React state plus a small sync class per conversation | Approved (step 3) |
| D15 | Plain SQL (`JdbcClient`) in workspace, conversation and messaging; JPA stays in identity | Approved (step 2) |
| D16 | Workspace changes reach the conversation module as synchronous in-transaction events | Approved (step 2) |
| D17 | Lock order for message writes (send, edit, delete): conversation row first, then membership rows | Approved (step 2) |
| D18 | Server sends `ready` after registering a connection; clients catch up only after it | Approved (step 3) |
| D19 | Clients wait 1 s for a missing change number before fetching; display and cursor are tracked separately | Approved (step 3) |
| D20 | Redis may be down at any time, start-up included: the subscription is retried in the background, publishes fail at once instead of queueing, reconnects are tried at least every 2 s | Approved (step 4) |
| D21 | Load balancer and deploys use readiness, which excludes Redis | Approved (step 4) |
| D22 | The server pings and clients answer, instead of a client timer; silent connections are closed on both sides | Approved (step 5; changes §8) |
| D23 | Presence changes made by Lua scripts, not separate `ZADD`/`ZREM` calls (refines D7) | Approved (step 5) |
| D24 | No membership cache for typing | Approved (step 5; changes §8) |
| D25 | Files opened through a redirect from our API, on the site's own `/files/*` path | Approved (step 6) |
| D26 | Search covers one workspace at a time; pages continue from the last result's time and ID | Approved (step 6) |
| D27 | 200 MB of files per workspace, reserved under an advisory lock | Approved (step 6) |
| D28 | A message needs text or a file | Approved (step 6; amends PRD 3.5) |
| D29 | The sender can delete a message, and in a channel the workspace owner can too; both also in archived channels (§5) | Approved (2026-12-25; amends PRD 3.3 and 3.5) |
| D30 | A virtual thread for every frame and close, and limits of 5 s per write and 512 KB waiting (§6, slow clients) | Approved (2026-12-26) |
| D31 | Each demo visitor owns a private workspace; the teammates' actions are rows claimed with `SKIP LOCKED`; the demo hears about messages only after commit (§19) | Approved (2026-12-26) |
| D32 | Demo limits as in §19 | Approved (2026-12-26) |
| D33 | Below 768 px the list of conversations covers the chat, opened by a button. What arrives behind it stays unread | Approved (2026-12-26) |
| D34 | 20 new channels per hour and user (§9) | Approved (2026-12-26) |
| D35 | Grafana 12.4, not 13: with 192 MB, version 13 never finished starting and used all cores (measured) | 2026-12-26 |
| D36 | App containers get 768 MB, half of it for the Java heap, and `MALLOC_ARENA_MAX=2`; the web container 192 MB. With 1000 connections the earlier 640 MB and 64 MB were used up (measured locally) | 2026-12-26 |
| D37 | The web container gets 384 MB instead of 192, and the shared Caddy 512 instead of 256. Each holds 64 KB per open connection. With 1000 connections the smaller limits were never exceeded, but Go's garbage collector took 90 % of their CPU time (measured locally: 262 % and 179 % of a core before, 16 % and 14 % after) | 2026-12-27 |
| D38 | The web container's Caddy closes an unused connection to an app after 30 s. Tomcat does it after 60 s and Caddy's default is 2 minutes, so a request could be sent on a connection that was just closing: 1 of 8389 sends got a 502 that way in a load test. Caddy doesn't repeat a POST by itself; the client does, with the same message ID | 2026-12-27 |

---

## 18. Build order

1. Skeleton: build, local Compose (PostgreSQL, Redis), migrations, sign-up and sign-in, CI, ArchUnit rules.
2. Workspaces, invites, channels, DMs, membership; sending and history over REST with numbering and de-duplication (§5).
3. WebSocket on one instance: live events, gap detection, catch-up, reconnect.
4. Redis bridge and two instances; failover; deploy the stack to `chat.kushagrarawat.dev`.
5. Read positions and unread counts, typing, presence, rate limits.
6. Attachments, search.
7. Demo workspaces and sample activity; metrics and Grafana; k6 load test.
8. Handbook, study guide, podcast episodes.

Each step ends with its tests run and the results reported.

---

## 19. The public demo (PRD 3.10)

One visitor alone must see a chat that is alive, and strangers must never meet each other on the developer's site. So each visitor gets a workspace of their own.

**Starting.** `POST /api/demo` needs no sign-in. In one transaction it creates an account for the visitor ("Guest", with no usable password), three sample teammates, and a workspace that the visitor owns, with channels, a direct message and some history. Then it signs the visitor in. Someone who already has a demo gets the same one back.

**Module.** `demo` owns `demo_workspace` (when it ends, the second-browser token), `demo_person` (which account plays whom) and `demo_event`. Everything else it does through the other modules' `api` packages, so sample messages pass the same numbering, membership checks and live events as real ones. Nothing depends on it. Messaging only announces "a message was sent", after the commit. The demo listens: for a real account it returns at once, without a query, and for a demo account it goes on on another thread. So it can neither slow down nor break a real chat.

**Scripted teammates.** What a teammate does next is a row in `demo_event` with the time it is due: type, or post this text. Both instances look for due rows every second and claim them with `FOR UPDATE SKIP LOCKED` (§11). The message is stored and its row deleted in one transaction, so it is posted exactly once even if an instance dies half way. Only the first row of each demo can be claimed, so two instances can't swap an answer with the one before it. When the visitor writes, a teammate types and answers, and the answers point at things to try: editing, search, unread counts. After 30 answers they fall silent. An action that is refused, because the visitor removed that teammate or archived the channel, is dropped, and so is one that fails: a missing line is no loss, but one that is tried for ever would hold up the others.

**Lock order.** A demo's own row first, then its `demo_event` rows, then the other modules' rows. Planning an answer and the clean-up start with the first, doing an event starts with the second, and none goes back. So the clean-up can run while people are still writing.

**Second browser.** The visitor can create a link that signs its reader in as one of the teammates: a random token, stored only as a hash and carried after the `#`, like an invite. From then on the script is over, because two people are chatting. Opened in the visitor's own browser, the page explains why it needs another one instead of replacing their sign-in.

**Limits.** Demo accounts are marked as such in their sign-in session, so most checks need no query. They have no password: the only ways in are starting a demo and the second-browser link.

| What | Limit |
|---|---|
| Starting a demo | 10 a day per address, 200 at the same time in total |
| Sending or editing | 5 per 10 seconds, and 300 a day per person |
| Creating channels | 20 per hour, as for everyone |
| Attachments, invite links, more workspaces, joining others | none |

**The end.** Every 10 minutes each instance claims demos older than 24 hours and deletes each in its own transaction: the workspace with everything in it, then its accounts and their sign-in sessions. Open tabs are told `workspace.removed`.
