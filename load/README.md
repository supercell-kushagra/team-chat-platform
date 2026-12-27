# Load test

Many people are connected, each in one of 10 teams, and write to their team about every 5 seconds. The test
measures how long it takes until a message is confirmed to its sender, and until it has arrived at the others.
It fails if a message is refused, a connection is lost, or an event is never pushed.

It needs Docker, and nothing else. The numbers mean something only together with the machine, the network and
the settings they were measured with.

## 1. Accounts

`prepare.js` creates 200 people and signs them in. It runs inside the chat's private network, because from
outside one address can create only 10 accounts per hour. The limits stay on for everybody else.

For the local stack (see the main README):

```bash
docker run --rm -i --network chat-stack_internal grafana/k6:2.4.0 run --quiet - < load/prepare.js > load/accounts.json
```

For a server, from your own computer:

```bash
ssh deploy@SERVER_IP 'docker run --rm -i --network team-chat_internal grafana/k6:2.4.0 run --quiet -' < load/prepare.js > load/accounts.json
```

`accounts.json` holds sign-ins that are valid for 8 hours. Git ignores it.

## 2. The test

From another computer than the server, or they would compete for the CPU:

```bash
docker run --rm -v "$PWD/load:/load:ro" -e BASE=https://CHAT_DOMAIN grafana/k6:2.4.0 run --quiet /load/chat.js
```

For the local stack, `--network chat-stack_internal` and `-e BASE=http://web`.

| Setting | Default | Meaning |
|---|---|---|
| `TABS` | 1 | connections per person; only the first one writes |
| `EVERY` | 5 | seconds between two messages of one person, on average (not under 1: that is the limit) |
| `RAMP` | 30 | seconds until everybody is connected |
| `HOLD` | 180 | seconds of writing after that |

"Time to deliver" goes from just before sending to the arrival at another connection, so it includes the way
to the server and back. All readings come from one computer's clock. The dashboard shows the server's part.

A message that is missing at the very end can't be noticed, only a hole between two that arrived.

"Loaded on connecting instead" is no loss. Two messages may overtake each other just while somebody connects,
and then one is not pushed to them. The app loads the latest messages when its connection is ready, and so
does the test: only a message that came neither way counts as missing.

## 3. Clean up

Deletes the test's workspaces, messages, sign-ins and accounts, and nothing else:

```bash
docker exec -i chat-stack-postgres-1 psql -v ON_ERROR_STOP=1 -U chat -d chat < load/cleanup.sql                     # local
ssh deploy@SERVER_IP 'docker exec -i team-chat-postgres-1 psql -v ON_ERROR_STOP=1 -U chat -d chat' < load/cleanup.sql  # server
```
