// The load test (PRD 6.4, see README.md): many people connected, everyone writing to their team.
import http from 'k6/http'
import { WebSocket } from 'k6/websockets'
import { Counter, Rate, Trend } from 'k6/metrics'

const BASE = __ENV.BASE || 'http://localhost:8088'
const TABS = Number(__ENV.TABS || 1) // connections per person; only the first one writes
const EVERY = Number(__ENV.EVERY || 5) // seconds between two messages of one person
const RAMP = Number(__ENV.RAMP || 30) // seconds until all are connected
const HOLD = Number(__ENV.HOLD || 180) // seconds of writing after that
const TAIL = 5 // seconds to wait for the last messages

const { workspace, people } = JSON.parse(open(__ENV.ACCOUNTS || './accounts.json'))

export const options = {
  scenarios: {
    tabs: { executor: 'per-vu-iterations', vus: people.length * TABS, iterations: 1, maxDuration: `${RAMP + HOLD + 60}s` },
  },
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max'],
  thresholds: { sends_failed: ['rate==0'], missed: ['count==0'], connections_lost: ['count==0'] },
}

const connected = new Counter('connections_opened')
const lost = new Counter('connections_lost')
const connecting = new Trend('time_to_ready', true)
const sending = new Trend('time_to_confirm', true)
const delivery = new Trend('time_to_deliver', true)
const failed = new Rate('sends_failed')
const received = new Counter('messages_received')
const missed = new Counter('missed')
const loadedInstead = new Counter('loaded_instead')

/** A message says when it was sent. Everybody here reads the same clock, that of this computer. */
const text = () => `Load test message, sent at ${Date.now()}`
const sentAt = (body) => Number(body.slice(body.lastIndexOf(' ') + 1))

export default function () {
  const me = people[(__VU - 1) % people.length]
  const writes = __VU <= people.length
  const begin = Date.now() + Math.random() * RAMP * 1000 // spread out, as people come to work
  // Counted from the start of this VU. They all start together.
  const lastSend = Date.now() + (RAMP + HOLD) * 1000
  const end = lastSend + TAIL * 1000
  setTimeout(() => {
    const opened = Date.now()
    const socket = new WebSocket(`${BASE.replace(/^http/, 'ws')}/ws?workspaceId=${workspace}`, null, {
      headers: { Cookie: `SESSION=${me.session}`, Origin: BASE },
    })
    const numbers = new Set()
    let loaded = new Set()
    let ready = false
    let timer

    socket.onmessage = ({ data }) => {
      const now = Date.now()
      const frame = JSON.parse(data)
      if (frame.type === 'ping') {
        socket.send('{"type":"heartbeat"}')
      } else if (frame.type === 'ready') {
        ready = true
        connected.add(1)
        connecting.add(now - opened)
        load()
        if (writes) setTimeout(write, Math.random() * EVERY * 1000)
      } else if (frame.type === 'message' && frame.data.conversationId === me.channel) {
        numbers.add(frame.data.seq)
        received.add(1)
        delivery.add(now - sentAt(frame.data.body))
      }
    }

    // As the app does: once the connection is ready, load the latest messages.
    async function load() {
      const response = await http.asyncRequest('GET', `${BASE}/api/conversations/${me.channel}/messages`, null,
        { headers: { Cookie: `SESSION=${me.session}` }, tags: { name: 'load' } })
      if (response.status === 200) loaded = new Set(response.json().messages.map((m) => m.seq))
    }

    async function write() {
      if (Date.now() > lastSend) return
      timer = setTimeout(write, EVERY * 1000 * (0.5 + Math.random())) // EVERY on average
      const response = await http.asyncRequest('POST', `${BASE}/api/conversations/${me.channel}/messages`,
        JSON.stringify({ clientMessageId: crypto.randomUUID(), body: text() }),
        { headers: { Cookie: `SESSION=${me.session}; XSRF-TOKEN=${me.csrf}`, 'X-XSRF-TOKEN': me.csrf, 'Content-Type': 'application/json' }, tags: { name: 'send' } })
      failed.add(response.status !== 201)
      if (response.status === 201) sending.add(response.timings.duration)
    }

    let finished = false
    const finish = setTimeout(() => {
      finished = true
      clearTimeout(timer)
      // Numbers have no gaps, so a hole between the first and the last one is a message that wasn't pushed.
      // Two messages may overtake each other while somebody connects: the later one goes out just before,
      // the earlier one just after. The load above has the later one, so only the other holes are losses.
      for (let n = Math.min(...numbers); n < Math.max(...numbers); n++) {
        if (!numbers.has(n)) (loaded.has(n) ? loadedInstead : missed).add(1)
      }
      socket.close()
    }, end - Date.now())
    socket.onclose = () => {
      if (finished) return
      lost.add(1)
      clearTimeout(timer)
      clearTimeout(finish)
    }
    socket.onerror = (e) => {
      if (!ready) console.error(`not connected: ${e.error}`)
    }
  }, begin - Date.now())
}

export function handleSummary({ metrics }) {
  const value = (name, key) => metrics[name]?.values[key] ?? 0
  const ms = (name) => ['p(50)', 'p(95)', 'p(99)', 'max'].map((k) => `${k} ${Math.round(value(name, k))} ms`).join('   ')
  const tried = value('sends_failed', 'passes') + value('sends_failed', 'fails')
  const lines = [
    `${BASE}: ${people.length} people, ${TABS} connection(s) each, a message every ${EVERY} s each, for ${HOLD} s`,
    `connections      ${value('connections_opened', 'count')} opened of ${people.length * TABS}, ${value('connections_lost', 'count')} lost`,
    `messages         ${tried} sent (${(tried / (RAMP / 2 + HOLD)).toFixed(1)} per second), ${value('sends_failed', 'passes')} refused or failed`,
    `pushed           ${value('messages_received', 'count')} received, ${value('missed', 'count')} missing, ${value('loaded_instead', 'count')} loaded on connecting instead`,
    `time to ready    ${ms('time_to_ready')}`,
    `time to confirm  ${ms('time_to_confirm')}`,
    `time to deliver  ${ms('time_to_deliver')}`,
  ]
  return { stdout: lines.join('\n') + '\n' }
}
