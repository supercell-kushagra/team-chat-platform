// @vitest-environment jsdom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from './App'
import type { Conversation } from './api/chat'
import type { CurrentUser } from './auth/AuthContext'
import { SESSION_ENDED, type Frame } from './realtime/liveSocket'

const asha: CurrentUser = { id: 'asha', email: 'asha@example.com', displayName: 'Asha', demo: false }
const guest: CurrentUser = { id: 'guest', email: 'demo-1@demo.invalid', displayName: 'Guest', demo: true }
const arjun: CurrentUser = { id: 'arjun', email: 'demo-2@demo.invalid', displayName: 'Arjun', demo: true }

// ---- The server, as far as these pages need it ----

let signedIn: CurrentUser | null
let demosStarted: number
let requests: string[]
/** What a test wants answered differently, by method and path. */
let instead: Record<string, () => Response>

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status })
const problem = (status: number, detail: string) => json(status, { status, detail })
const demoOf = (user: CurrentUser) => ({ workspaceId: 'demo', endsAt: '2026-12-27T09:30:00Z', visitor: user === guest })
const conversation = (id: string) =>
  ({ id, workspaceId: 'any', kind: 'CHANNEL', name: id, defaultChannel: id === 'general', joined: true, lastMessageSeq: 0, lastReadSeq: 0 }) as Conversation

function answer(method: string, path: string, body: string): Response {
  if (path === '/api/demo/join') {
    if (body !== '{"token":"secret"}') return problem(404, 'This link is invalid, or the demo has ended')
    signedIn = arjun
    return json(200, demoOf(arjun))
  }
  if (method === 'POST' && path === '/api/demo') {
    demosStarted++
    signedIn = guest
    return json(201, demoOf(guest))
  }
  if (path === '/api/auth/logout') {
    signedIn = null
    return new Response(null, { status: 204 })
  }
  if (!signedIn) return problem(401, 'Sign in first')
  if (path === '/api/auth/me') return json(200, signedIn)
  if (path === '/api/demo') return signedIn.demo ? json(200, demoOf(signedIn)) : problem(404, 'You are not in a demo')
  if (path === '/api/demo/link') return json(201, { token: 'secret', teammate: 'Arjun' })
  if (path === '/api/workspaces') return json(200, [])
  const [, , kind, id, part] = path.split('/')
  if (kind === 'conversations') {
    return json(200, part?.startsWith('messages') ? { messages: [], hasMore: false, lastChangeSeq: 0 } : conversation(id))
  }
  if (part === 'conversations') return json(200, [conversation('general'), conversation('launch')])
  if (part === 'members') return json(200, [])
  if (part === 'presence') return json(200, { online: [] })
  return json(200, { id, name: 'Kettle', role: signedIn === arjun ? 'MEMBER' : 'OWNER', demo: id === 'demo', createdAt: '2026-12-26T09:30:00Z' })
}

type Socket = { onmessage?: (message: { data: string }) => void; onclose?: (event: { code: number }) => void }
let sockets: Socket[]
const push = (frame: Frame) => act(() => sockets.at(-1)!.onmessage!({ data: JSON.stringify(frame) }))
const hangUp = (code: number) => act(() => sockets.at(-1)!.onclose!({ code }))

// ---- The browser ----

function open(path: string) {
  window.history.replaceState(null, '', path)
  render(<App />)
}

const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))
const page = () => within(screen.getByRole('main'))
const inTheDemo = () => screen.findByText(/Only you can see this demo/)
const made = (request: string) => requests.filter((r) => r === request).length

beforeEach(() => {
  signedIn = null
  demosStarted = 0
  requests = []
  instead = {}
  sockets = []
  document.cookie = 'XSRF-TOKEN=token'
  sessionStorage.clear()
  Element.prototype.scrollIntoView = () => {} // not in jsdom
  vi.stubGlobal('fetch', async (path: string, { method = 'GET', body = '' }: { method?: string; body?: string }) => {
    requests.push(`${method} ${path}`)
    return (instead[`${method} ${path}`] ?? (() => answer(method, path, body)))()
  })
  vi.stubGlobal(
    'WebSocket',
    function () {
      const socket: Socket & { send: () => void; close: () => void } = { send: () => {}, close: () => {} }
      sockets.push(socket)
      return socket
    },
  )
})
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('the demo', () => {
  it('gives a visitor a workspace of their own, without invitations and files', async () => {
    open('/demo')
    await screen.findByRole('button', { name: 'Start the demo' })
    expect(demosStarted).toBe(0) // only opening the page starts nothing
    click('Start the demo')
    await inTheDemo()
    await screen.findByRole('button', { name: 'Send' })
    expect(window.location.pathname).toBe('/w/demo/c/general')
    expect(screen.queryByRole('button', { name: 'Attach files' })).toBeNull()
    expect(screen.queryByRole('link', { name: 'Invite people' })).toBeNull()
  })

  it('is opened again, not started again, by a browser that is in one', async () => {
    signedIn = guest
    open('/demo')
    await inTheDemo()
    expect(demosStarted).toBe(0)
  })

  it('can be left, and the next one is not left at once', async () => {
    signedIn = guest
    const sure = vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValue(true)
    open('/w/demo')
    await inTheDemo()
    click('Leave demo')
    expect(sure).toHaveBeenCalledOnce()
    expect(window.location.pathname).toBe('/w/demo/c/general')

    click('Leave demo')
    await screen.findByRole('button', { name: 'Start the demo' })
    expect(signedIn).toBeNull()
    click('Start the demo')
    await inTheDemo()
    await screen.findByRole('button', { name: 'Send' })
    expect(made('POST /api/auth/logout')).toBe(1)
    expect(signedIn).toBe(guest)
  })

  it.each([
    ['the live connection says so', () => push({ type: 'workspace.removed', data: { workspaceId: 'demo' } })],
    ['the live connection is closed', () => hangUp(SESSION_ENDED)],
    ['the live connection is refused', () => hangUp(1006)],
  ])('tells its visitor when it has ended, and offers another: %s', async (_how, end) => {
    signedIn = guest
    open('/w/demo')
    await inTheDemo()
    signedIn = null // the server has deleted the account
    end()
    await screen.findByText('That demo has ended, or you were removed from it.')
    await screen.findByRole('link', { name: 'Sign in' }) // nobody is signed in any more
    click('Start the demo')
    await inTheDemo()
    expect(demosStarted).toBe(1)
  })

  it('tells a teammate who was removed from it, and lets them start one of their own', async () => {
    signedIn = arjun
    open('/w/demo')
    await screen.findByText(/You are Arjun in this demo/)
    instead['GET /api/demo'] = () => problem(404, 'You are not in a demo')
    push({ type: 'workspace.removed', data: { workspaceId: 'demo' } })
    await screen.findByText('That demo has ended, or you were removed from it.')
    screen.getByRole('button', { name: 'Start the demo' })
  })

  it('is joined from a second browser as a teammate, who cannot invite another', async () => {
    open('/demo#secret')
    await screen.findByRole('button', { name: 'Join the demo' })
    click('Join the demo')
    await screen.findByText(/You are Arjun in this demo/)
    expect(screen.queryByRole('button', { name: 'Join from a second browser' })).toBeNull()
    expect(demosStarted).toBe(0)
    expect(requests.join()).not.toContain('secret') // it would end up in the access log
  })

  it('explains the link for the second browser to someone who opens it in the first', async () => {
    signedIn = guest
    open('/demo#secret')
    await screen.findByText(/This link is for a second browser/)
    fireEvent.click(screen.getByRole('link', { name: 'Back to the demo' }))
    await inTheDemo()
    expect(made('POST /api/demo/join')).toBe(0)
  })

  it.each([['/demo', 'Start the demo'], ['/demo#secret', 'Join the demo']])(
    'never replaces the sign-in to a real account: %s',
    async (path, button) => {
      signedIn = asha
      open(path)
      await screen.findByText(/You're signed in as Asha/)
      expect(screen.queryByRole('button', { name: button })).toBeNull()
      fireEvent.click(page().getByRole('button', { name: 'Sign out' }))
      await screen.findByRole('button', { name: button })
    },
  )

  it.each([
    ['/demo', 'POST /api/demo', 429, 'Many demos were started from your network today. Please try again later.'],
    ['/demo', 'POST /api/demo', 409, 'Too many people are trying the demo right now. Please come back later'],
    ['/demo#secret', 'POST /api/demo/join', 429, 'That was a lot of tries. Please wait a minute.'],
    ['/demo#secret', 'POST /api/demo/join', 404, 'This link is invalid, or the demo has ended'],
    ['/demo', 'POST /api/demo', 0, 'No answer from the server. Please try again.'],
  ])('says why it did not work, and can be tried again: %s %s %i', async (path, request, status, text) => {
    instead[request] = () => {
      if (status === 0) throw new TypeError('Failed to fetch')
      return problem(status, status === 429 ? 'Too many requests. Try again in 8640 s' : text)
    }
    open(path)
    const button = path === '/demo' ? 'Start the demo' : 'Join the demo'
    await screen.findByRole('button', { name: button })
    click(button)
    expect((await screen.findByRole('alert')).textContent).toBe(text)

    instead = {}
    click(button)
    await screen.findByText(/in this demo|Only you can see this demo/)
  })

  it('creates one link for the second browser, however often it is shown', async () => {
    signedIn = guest
    open('/w/demo')
    await inTheDemo()
    const shown = () => screen.queryByLabelText<HTMLInputElement>(/to be Arjun there/)?.value
    await act(async () => click('Join from a second browser'))
    expect(shown()).toBe(`${window.location.origin}/demo#secret`)
    click('Hide the link')
    expect(shown()).toBeUndefined()
    click('Join from a second browser')
    expect(shown()).toBe(`${window.location.origin}/demo#secret`)
    expect(made('POST /api/demo/link')).toBe(1)
  })

  it('says why there is no link', async () => {
    signedIn = guest
    instead['POST /api/demo/link'] = () => problem(409, 'There is nobody left to join as: all teammates were removed')
    open('/w/demo')
    await inTheDemo()
    click('Join from a second browser')
    await screen.findByText('There is nobody left to join as: all teammates were removed')
  })

  it('does not offer its accounts to create workspaces, which the server refuses', async () => {
    signedIn = guest
    open('/')
    await screen.findByText(/With an account of your own/)
    expect(screen.queryByRole('button', { name: 'Create' })).toBeNull()
  })
})

describe('a workspace', () => {
  const atWork = () => screen.findByRole('button', { name: 'Attach files' })

  it('has invitations and files, and nothing about demos', async () => {
    signedIn = asha
    open('/w/w1')
    await atWork()
    screen.getByRole('link', { name: 'Invite people' })
    screen.getByRole('button', { name: 'Sign out' })
    expect(screen.queryByText(/demo/i)).toBeNull()
  })

  it('keeps its live connection when another conversation is opened', async () => {
    signedIn = asha
    open('/w/w1')
    await atWork()
    fireEvent.click(screen.getByRole('link', { name: '#launch' }))
    await screen.findByRole('heading', { name: '#launch' })
    expect(sockets).toHaveLength(1)
  })

  describe('on a small screen', () => {
    const list = () => screen.getByRole('button', { name: /Channels|Close/ })
    const isOpen = () => list().getAttribute('aria-expanded') === 'true'
    const read = (id: string) => made(`POST /api/conversations/${id}/read`)
    const arrives = (conversationId: string, seq: number) =>
      push({
        type: 'message',
        data: {
          id: `${conversationId}-${seq}`, conversationId, seq, changeSeq: seq, senderId: 'bob', clientMessageId: `c-${seq}`,
          body: `number ${seq}`, deleted: false, createdAt: '2026-12-26T09:30:00Z', editedAt: null,
        },
      })
    let grow: () => void

    beforeEach(async () => {
      grow = () => {}
      vi.stubGlobal('matchMedia', () => ({
        addEventListener: (_: string, listener: () => void) => (grow = listener),
        removeEventListener: () => (grow = () => {}),
      }))
      instead['POST /api/conversations/general/read'] = () => json(200, { lastReadSeq: 1 })
      signedIn = asha
      open('/w/w1/c/general')
      await atWork()
    })

    it('shows the list on request, until something in it is chosen', async () => {
      expect(isOpen()).toBe(false)
      fireEvent.click(list())
      expect(isOpen()).toBe(true)
      fireEvent.click(screen.getByText('Direct messages')) // not something to choose
      expect(isOpen()).toBe(true)
      fireEvent.click(screen.getByRole('link', { name: '#launch' }))
      expect(isOpen()).toBe(false)
      await screen.findByRole('heading', { name: '#launch' })

      fireEvent.click(list())
      fireEvent.click(list())
      expect(isOpen()).toBe(false)
    })

    it('does not take a message for read while the list covers it', async () => {
      fireEvent.click(list())
      arrives('general', 1)
      within(screen.getByRole('link', { name: /#general/ })).getByLabelText('1 unread')
      await new Promise((resolve) => setTimeout(resolve, 500)) // longer than reading takes to be reported
      expect(read('general')).toBe(0)
      fireEvent.click(list())
      await waitFor(() => expect(read('general')).toBe(1))
    })

    it('says on the button how much is unread in the list', () => {
      arrives('launch', 1)
      arrives('launch', 2)
      arrives('general', 1) // open, so it is being read
      within(list()).getByLabelText('2 unread')
    })

    it('covers nothing once the window is wide enough for both', async () => {
      fireEvent.click(list())
      act(() => grow())
      expect(isOpen()).toBe(false)
    })
  })

  it('says so when someone was removed from it', async () => {
    signedIn = asha
    open('/w/w1')
    await atWork()
    push({ type: 'workspace.removed', data: { workspaceId: 'w1' } })
    screen.getByText(/You're no longer a member of this workspace/)
  })

  it('asks to sign in again when the sign-in has ended, and then opens where it was', async () => {
    signedIn = asha
    open('/w/w1/c/launch')
    await atWork()
    signedIn = null
    hangUp(SESSION_ENDED)
    await screen.findByRole('heading', { name: 'Sign in' })
    instead['POST /api/auth/login'] = () => json(200, (signedIn = asha))
    fireEvent.submit(document.querySelector('form')!)
    await atWork()
    await waitFor(() => expect(window.location.pathname).toBe('/w/w1/c/launch'))
  })
})
