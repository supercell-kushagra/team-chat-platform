// Creates the accounts for the load test, signs them in, and prints them as JSON (see README.md).
//
// It has to run inside the chat's private Docker network. From outside, one address may create only 10
// accounts per hour, and that stays so. Inside, this script can say which address each person has, as
// the edge proxy does for real visitors.
import http from 'k6/http'
import { fail } from 'k6'

const BASE = __ENV.BASE || 'http://web'
const PEOPLE = Number(__ENV.PEOPLE || 200)
const TEAMS = Number(__ENV.TEAMS || 10)

export const options = { setupTimeout: '10m', iterations: 1, vus: 1, noCookiesReset: true }

// Each test run has its own accounts. The ending never belongs to a real address (RFC 2606).
const run = Date.now().toString(36)

class Person {
  constructor(i) {
    this.email = `load-${run}-${i}@loadtest.invalid`
    this.name = `Load ${i + 1}`
    this.address = `198.18.${i >> 8}.${i & 255}` // reserved for tests (RFC 2544)
    this.cookies = {}
  }

  request(method, path, body) {
    return {
      method,
      url: BASE + path,
      body: body ? JSON.stringify(body) : null,
      params: {
        jar: new http.CookieJar(), // empty: the session cookie is "Secure", which k6 wouldn't send over http
        headers: {
          Cookie: Object.entries(this.cookies).map(([k, v]) => `${k}=${v}`).join('; '),
          'X-XSRF-TOKEN': this.cookies['XSRF-TOKEN'] || '',
          'X-Forwarded-For': this.address,
          'X-Forwarded-Proto': 'https',
          'Content-Type': 'application/json',
        },
      },
    }
  }

  take(response) {
    if (response.status >= 300) fail(`${this.name}: ${response.request.method} ${response.url}: ${response.status} ${response.body}`)
    for (const [name, [cookie]] of Object.entries(response.cookies)) if (cookie.value) this.cookies[name] = cookie.value
    return response.body ? response.json() : null
  }
}

/** The same request for everybody, 10 at a time. */
function all(people, method, path, body = () => null) {
  const answers = []
  for (let i = 0; i < people.length; i += 10) {
    const some = people.slice(i, i + 10)
    http.batch(some.map((p) => p.request(method, typeof path === 'string' ? path : path(p), body(p)))).forEach((r, k) => answers.push(some[k].take(r)))
  }
  return answers
}

export function setup() {
  const people = Array.from({ length: PEOPLE }, (_, i) => new Person(i))
  all(people, 'GET', '/api/auth/csrf')
  const password = `${run}-${Math.random().toString(36).slice(2)}`
  all(people, 'POST', '/api/auth/register', (p) => ({ email: p.email, password, displayName: p.name }))
  all(people, 'GET', '/api/auth/csrf')
  all(people, 'POST', '/api/auth/login', (p) => ({ email: p.email, password }))
  all(people, 'GET', '/api/auth/csrf') // a new token comes with the sign-in

  const [owner, ...others] = people
  const one = (method, path, body) => all([owner], method, path, () => body)[0]
  const workspace = one('POST', '/api/workspaces', { name: 'Load test' }).id
  const { token } = one('POST', `/api/workspaces/${workspace}/invites`)
  all(others, 'POST', '/api/invites/accept', () => ({ token }))

  // One channel per team, as in a company: a message goes to a team, not to everybody.
  const channels = Array.from({ length: TEAMS }, (_, t) =>
    one('POST', `/api/workspaces/${workspace}/channels`, { name: `team-${t + 1}`, privateChannel: false }).id)
  people.forEach((p, i) => (p.channel = channels[i % TEAMS]))
  // The owner is in all of them already, and leaves those of the other teams.
  channels.slice(1).forEach((c) => one('POST', `/api/conversations/${c}/leave`))
  all(others, 'POST', (p) => `/api/conversations/${p.channel}/join`)

  return { workspace, people: people.map((p) => ({ session: p.cookies.SESSION, csrf: p.cookies['XSRF-TOKEN'], channel: p.channel })) }
}

export default function () {}

export function handleSummary({ setup_data }) {
  return { stdout: JSON.stringify(setup_data) + '\n' }
}
