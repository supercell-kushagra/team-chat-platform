# Deployment runbook

How Team Chat is built, deployed, checked and rolled back. Background: sections 6 and 15 of
[ARCHITECTURE.md](../architecture/ARCHITECTURE.md).

## What runs where

| Where | What | Managed by |
|---|---|---|
| `/srv/edge` on the server | Shared Caddy (ports 80/443, HTTPS certificates), one block per project | By hand; its files live in the marketplace project's repository |
| `/srv/team-chat` | `compose.yaml`, `deploy.sh`, `grafana/` (dashboard), `.env` (secrets), `release.env` (current version) | Deploy job (except `.env`) |
| GitHub Container Registry | `team-chat-backend` and `team-chat-web`, tagged with the Git commit SHA | `images` CI job |

## One-time setup

The server already has Docker, the `deploy` user, the firewall and the edge proxy from the marketplace
project. `SERVER_IP` and `CHAT_DOMAIN` (for example `chat.example.dev`) stand for the real values.

### 1. DNS

`CHAT_DOMAIN` must point to the server. A wildcard `*` record already covers it; otherwise add an `A`
record. Check with `dig +short A CHAT_DOMAIN`: it should print the server's IP.

### 2. Folder and passwords (on the server, as `deploy`)

```bash
sudo mkdir -p /srv/team-chat && sudo chown deploy:deploy /srv/team-chat
(umask 077; set -C; cat > /srv/team-chat/.env <<EOF
DB_PASSWORD=$(openssl rand -hex 24)
FILES_ACCESS_KEY=GK$(openssl rand -hex 12)
FILES_SECRET_KEY=$(openssl rand -hex 32)
FILES_RPC_SECRET=$(openssl rand -hex 32)
EOF
)
```

The `FILES_` values are for Garage, the file store. `set -C` refuses to overwrite the file: replacing it
would lock the app out of a database and file store that already exist.

PostgreSQL takes the password only when its data volume is first created. Changing it in `.env` later
does not change it in the database.

### 3. Edge proxy

Add this block to `infrastructure/edge/Caddyfile` in the marketplace repository:

```
{$CHAT_HOST} {
	encode zstd gzip
	header {
		Strict-Transport-Security "max-age=31536000"
		X-Content-Type-Options "nosniff"
		Referrer-Policy "strict-origin-when-cross-origin"
		X-Frame-Options "DENY"
	}
	reverse_proxy team-chat-web:80
}
```

On the server, **set the hostname before switching to the new Caddyfile**. With `CHAT_HOST` unset the
block has no address, Caddy refuses the whole file, and the marketplace goes down with it:

```bash
grep -q '^CHAT_HOST=' /srv/edge/.env || printf '\nCHAT_HOST=CHAT_DOMAIN\n' >> /srv/edge/.env
```

Copy the new file next to the live one, as `/srv/edge/Caddyfile.new`. Then look at what changes, and let
Caddy check it:

```bash
cd /srv/edge
diff Caddyfile Caddyfile.new
docker compose run --rm --no-deps -v ./Caddyfile.new:/tmp/Caddyfile:ro caddy \
  caddy validate --config /tmp/Caddyfile --adapter caddyfile
```

Only if that is fine, switch, and keep the old file for the way back:

```bash
[ -e Caddyfile.before-chat ] || cp Caddyfile Caddyfile.before-chat
cp Caddyfile.new Caddyfile && docker compose up -d --force-recreate
# the way back: cp Caddyfile.before-chat Caddyfile && docker compose up -d --force-recreate
```

The marketplace is unreachable for a second or two during the restart. Until the first deployment
`https://CHAT_DOMAIN` answers 502: Caddy is running but there is no web container yet.

### 4. A deploy key for this repository (on your computer)

`YOUR_KEY` is the key you sign in to the server with.

```bash
[ -e ~/.ssh/team-chat-deploy ] || ssh-keygen -t ed25519 -N "" -C "github-actions-team-chat" -f ~/.ssh/team-chat-deploy
ssh -i YOUR_KEY deploy@SERVER_IP 'read -r k; f=~/.ssh/authorized_keys; grep -qxF "$k" $f || printf "\n%s\n" "$k" >> $f' < ~/.ssh/team-chat-deploy.pub
ssh -i ~/.ssh/team-chat-deploy -o IdentitiesOnly=yes -o BatchMode=yes deploy@SERVER_IP 'echo KEY OK'
```

### 5. GitHub settings

```bash
gh api -X PUT repos/{owner}/{repo}/environments/production
gh secret set DEPLOY_HOST        --env production --body SERVER_IP
gh secret set DEPLOY_SSH_KEY     --env production < ~/.ssh/team-chat-deploy
ssh-keygen -F SERVER_IP | grep ' ssh-ed25519 ' | gh secret set DEPLOY_KNOWN_HOSTS --env production
gh variable set PUBLIC_HOST      --env production --body CHAT_DOMAIN
gh variable set DEPLOY_ENABLED   --body true      # last: this turns deployment on
```

The third secret is the server's fingerprint, taken from the computer that already knows the server, not
asked for over the network now. If `ssh-keygen -F` prints no `ssh-ed25519` line, sign in once and compare
the fingerprint first.

The first deployment can be a repeat of the last run on `main`: `gh run rerun RUN_ID`.

`DEPLOY_ENABLED` is a repository variable, not an environment one. Delete it, or set it to anything else,
to stop deployments while CI keeps running.

## Normal deployment

Push to `main`. CI runs the tests, then:

1. `images` builds both images on an ARM runner, starts the whole stack from them with the production
   compose file (`startup-check.sh`), and pushes them only if it answers.
2. `deploy` copies `compose.prod.yaml`, the dashboard and `deploy.sh` to the server and runs `deploy.sh <commit-sha>`.
   That replaces `app-1`, waits until it is healthy, then replaces `app-2`, then the web container. If
   `app-1` doesn't become healthy it stops there, and `app-2` keeps serving the old version.
3. It checks `https://CHAT_DOMAIN/actuator/health/readiness`.

What users notice: their connection moves to the other instance and catches up. Replacing the web
container (there is only one) interrupts everyone for a second or two; clients reconnect by themselves.

**Migrations must work with the previous version's code**, because both versions run against one database
during a deploy, and after a rollback: add columns first, remove them in a later release.

## Checks and logs (on the server)

```bash
cd /srv/team-chat
alias dc='docker compose --env-file .env --env-file release.env'
dc ps
dc logs -f app-1 app-2
cat release.env            # the last version deployed successfully
docker stats --no-stream
docker compose --env-file .env --env-file release.env exec files /garage bucket info files   # attachments: count and size
```

## Dashboard

Grafana is reachable only from the server itself. Open a tunnel on your computer, then
<http://localhost:13000>:

```bash
ssh -N -L 13000:127.0.0.1:13000 deploy@SERVER_IP
```

To find everything about one request, take its `X-Request-Id` from the browser's network tab and search
both logs: `dc logs app-1 app-2 | grep THE_ID`.

## Rollback

```bash
cd /srv/team-chat
echo "$GITHUB_TOKEN_WITH_READ_PACKAGES" | docker login ghcr.io -u <github-user> --password-stdin
./deploy.sh <older-commit-sha>
docker logout ghcr.io
```

This restores code, not data: migrations that ran stay applied.
