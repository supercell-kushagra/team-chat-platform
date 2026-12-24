#!/usr/bin/env node
// Failover check (PRD 5.6, acceptance criteria 5 and 6) against the local two-instance stack
// (compose.stack.yaml). Two people chat through Caddy, as browsers do, while app-1 is stopped and
// started again, then app-2. Afterwards everything the senders saw confirmed must be on both screens
// exactly once, in one order, numbered 1..N.
//
//   node infrastructure/failover-check.mjs
import { execFile } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'

const BASE = 'http://localhost:8088'
// Just under the send limit of one per second (PRD 4), which applies here as to anyone.
const SEND_EVERY_MS = 1050
const here = dirname(fileURLToPath(import.meta.url))
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

const compose = (...args) =>
  promisify(execFile)('docker', ['compose', '-f', `${here}/compose.prod.yaml`, '-f', `${here}/compose.stack.yaml`, ...args], {
    env: { ...process.env, IMAGE_TAG: 'local', DB_PASSWORD: 'local-only' },
  })

class User {
  cookies = new Map()
  seen = new Map() // seq -> body: what is on this user's screen
  cursor = 0
  connections = 0
  sends = { confirmed: [], retried: 0, slowestMs: 0 }

  constructor(name) {
    this.name = name
  }

  get cookieHeader() {
    return [...this.cookies].map(([k, v]) => `${k}=${v}`).join('; ')
  }

  async api(method, path, body) {
    if (method !== 'GET' && !this.cookies.has('XSRF-TOKEN')) await this.api('GET', '/api/auth/csrf')
    const response = await fetch(BASE + path, {
      method,
      headers: {
        Cookie: this.cookieHeader,
        'X-XSRF-TOKEN': decodeURIComponent(this.cookies.get('XSRF-TOKEN') ?? ''),
        ...(body && { 'Content-Type': 'application/json' }),
      },
      body: body && JSON.stringify(body),
      signal: AbortSignal.timeout(10_000),
    })
    for (const cookie of response.headers.getSetCookie()) {
      const [pair] = cookie.split(';')
      const at = pair.indexOf('=')
      if (pair.slice(at + 1)) this.cookies.set(pair.slice(0, at), pair.slice(at + 1))
      else this.cookies.delete(pair.slice(0, at))
    }
    if (!response.ok) throw Object.assign(new Error(`${method} ${path}: ${response.status}`), { status: response.status })
    return response.status === 204 ? null : response.json()
  }

  async signUp() {
    const email = `${this.name}-${randomUUID()}@example.com`
    await this.api('POST', '/api/auth/register', { email, password: 'correct-horse', displayName: this.name })
    await this.api('POST', '/api/auth/login', { email, password: 'correct-horse' })
    // Signing in replaces the CSRF token.
    this.cookies.delete('XSRF-TOKEN')
  }

  // The browser client's rules, reduced: catch up on `ready` and `resync`, reconnect when closed.
  connect(workspaceId, conversationId) {
    this.closing = false
    const socket = new WebSocket(`${BASE.replace('http', 'ws')}/ws?workspaceId=${workspaceId}`, {
      headers: { Cookie: this.cookieHeader, Origin: BASE },
    })
    this.socket = socket
    socket.onmessage = async ({ data }) => {
      const frame = JSON.parse(data)
      if (frame.type === 'message') this.show(frame.data)
      if (frame.type === 'ping') socket.send('{"type":"heartbeat"}')
      if (frame.type === 'ready') this.connections++
      if (frame.type === 'ready' || frame.type === 'resync') {
        await this.catchUp(conversationId).catch(() => socket.close())
      }
    }
    socket.onclose = () => {
      if (!this.closing) setTimeout(() => this.connect(workspaceId, conversationId), 500 + Math.random() * 500)
    }
  }

  async catchUp(conversationId) {
    const changes = await this.api('GET', `/api/conversations/${conversationId}/messages/changes?after=${this.cursor}`)
    if (changes.reset) throw new Error('Too far behind for this check')
    changes.messages.forEach((m) => this.show(m))
    this.cursor = changes.lastChangeSeq
  }

  show(message) {
    this.seen.set(message.seq, message.body)
  }

  // A send without an answer, answered by the proxy, or told to slow down is repeated with the same ID.
  async send(conversationId, body) {
    const clientMessageId = randomUUID()
    const started = Date.now()
    for (;;) {
      try {
        const message = await this.api('POST', `/api/conversations/${conversationId}/messages`, { clientMessageId, body })
        this.sends.confirmed.push({ seq: message.seq, body })
        this.sends.slowestMs = Math.max(this.sends.slowestMs, Date.now() - started)
        return
      } catch (error) {
        if (error.status && ![429, 502, 503, 504].includes(error.status)) throw error
        this.sends.retried++
        await sleep(300)
      }
    }
  }

  close() {
    this.closing = true
    this.socket.close()
  }
}

const asha = new User('asha')
const bob = new User('bob')
await asha.signUp()
await bob.signUp()
const { id: workspaceId } = await asha.api('POST', '/api/workspaces', { name: 'Failover' })
const { token } = await asha.api('POST', `/api/workspaces/${workspaceId}/invites`)
await bob.api('POST', '/api/invites/accept', { token })
const general = (await asha.api('GET', `/api/workspaces/${workspaceId}/conversations`)).find((c) => c.defaultChannel).id
for (const user of [asha, bob]) {
  user.connect(workspaceId, general)
  while (user.connections === 0) await sleep(50)
}

let chatting = true
const chat = async (user) => {
  for (let n = 1; chatting; n++) {
    await user.send(general, `${user.name} ${n}`)
    await sleep(SEND_EVERY_MS)
  }
}
const chats = [chat(asha), chat(bob)]

for (const app of ['app-1', 'app-2']) {
  await sleep(2000)
  console.log(`stopping ${app}`)
  await compose('stop', app)
  await sleep(2000)
  console.log(`starting ${app}`)
  await compose('up', '-d', '--wait', '--no-deps', '--no-build', app)
}
await sleep(2000)
chatting = false
await Promise.all(chats)
await sleep(2000)
asha.close()
bob.close()

const confirmed = [...asha.sends.confirmed, ...bob.sends.confirmed].sort((x, y) => x.seq - y.seq)
const problems = []
confirmed.forEach(({ seq }, i) => {
  if (seq !== i + 1) problems.push(`confirmed message ${i + 1} has number ${seq}`)
})
for (const user of [asha, bob]) {
  for (const { seq, body } of confirmed) {
    if (user.seen.get(seq) !== body) problems.push(`${user.name} is missing or has a different number ${seq}`)
  }
  if (user.seen.size !== confirmed.length) problems.push(`${user.name} shows ${user.seen.size} of ${confirmed.length}`)
  console.log(
    `${user.name}: ${user.sends.confirmed.length} sent, ${user.seen.size} shown, connected ${user.connections} times, ` +
      `${user.sends.retried} send retries, slowest send ${user.sends.slowestMs} ms`,
  )
}
if (asha.connections + bob.connections < 4) problems.push('no client was moved: the check proved nothing')
if (problems.length) {
  console.error(`FAILED\n${problems.slice(0, 10).join('\n')}`)
  process.exit(1)
}
console.log(`OK: ${confirmed.length} confirmed messages, all on both screens, numbered 1..${confirmed.length}`)
