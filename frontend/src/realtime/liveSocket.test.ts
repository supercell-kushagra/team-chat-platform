import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { backoffDelay, LiveSocket, PING_TIMEOUT_MS, RESYNC_SPREAD_MS, TYPING_EVERY_MS, type LiveEvent } from './liveSocket'

describe('backoffDelay', () => {
  it('doubles from 1 s and stops at 30 s', () => {
    const top = (attempt: number) => backoffDelay(attempt, () => 1)
    expect([0, 1, 2, 3, 4, 5, 6, 10].map(top)).toEqual([1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000])
  })

  it('picks a random point between half the ceiling and all of it', () => {
    expect(backoffDelay(0, () => 0)).toBe(500)
    expect(backoffDelay(5, () => 0)).toBe(15000)
    expect(backoffDelay(5, () => 0.5)).toBe(22500)
  })
})

describe('LiveSocket', () => {
  let server: { onmessage?: (message: { data: string }) => void; onclose?: (event: { code: number }) => void; close: () => void; send: (data: string) => void }
  let sent: string[]
  let opened: number
  let addresses: string[]
  let heard: LiveEvent[]
  let socket: LiveSocket

  beforeEach(() => {
    vi.useFakeTimers()
    vi.stubGlobal('window', { location: { protocol: 'http:', host: 'test' } })
    vi.stubGlobal(
      'WebSocket',
      function (address: string) {
        opened++
        addresses.push(address)
        server = { close: () => {}, send: (data) => sent.push(data) }
        return server
      },
    )
    heard = []
    sent = []
    opened = 0
    addresses = []
    socket = new LiveSocket('w1', { checkAccess: async () => 'retry', onStatus: () => {}, onStopped: () => {} })
    socket.subscribe((event) => heard.push(event))
    socket.connect()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('on resync, tells subscribers to catch up once, within the spread, however many resyncs arrive', () => {
    server.onmessage?.({ data: '{"type":"resync"}' })
    server.onmessage?.({ data: '{"type":"resync"}' })
    vi.advanceTimersByTime(RESYNC_SPREAD_MS)
    expect(heard).toEqual([{ kind: 'ready' }])
  })

  it('drops a resync when the socket is closed first', () => {
    server.onmessage?.({ data: '{"type":"resync"}' })
    socket.close()
    vi.advanceTimersByTime(RESYNC_SPREAD_MS)
    expect(heard).toEqual([])
  })

  it('says that it is a reconnect only when it had a connection and lost it', async () => {
    const reconnecting = () => addresses.map((address) => address.endsWith('&reconnect=true'))
    server.onclose?.({ code: 1006 }) // the first one never came to be
    await vi.advanceTimersByTimeAsync(1000)
    expect(reconnecting()).toEqual([false, false])
    server.onmessage?.({ data: '{"type":"ready"}' })
    server.onclose?.({ code: 1006 })
    await vi.advanceTimersByTimeAsync(1000)
    expect(reconnecting()).toEqual([false, false, true])
    socket.close()
    socket.connect() // opened anew by the page
    expect(reconnecting()).toEqual([false, false, true, false])
  })

  it('answers a ping at once', () => {
    server.onmessage?.({ data: '{"type":"ping"}' })
    expect(sent).toEqual(['{"type":"heartbeat"}'])
    expect(heard).toEqual([])
  })

  it('replaces a connection that goes silent, but not one that is pinged', () => {
    server.onmessage?.({ data: '{"type":"ready"}' })
    vi.advanceTimersByTime(PING_TIMEOUT_MS - 1)
    server.onmessage?.({ data: '{"type":"ping"}' })
    vi.advanceTimersByTime(PING_TIMEOUT_MS - 1)
    expect(socket.status).toBe('live')
    vi.advanceTimersByTime(1)
    expect(socket.status).toBe('offline')
    vi.advanceTimersByTime(1000) // the first backoff
    expect(opened).toBe(2)
  })

  it('sends typing at most every 3 seconds per conversation, and only while live', () => {
    socket.typing('c1')
    expect(sent).toEqual([])
    server.onmessage?.({ data: '{"type":"ready"}' })
    socket.typing('c1')
    socket.typing('c1')
    socket.typing('c2')
    expect(sent.map((s) => (JSON.parse(s) as { conversationId: string }).conversationId)).toEqual(['c1', 'c2'])
    vi.advanceTimersByTime(TYPING_EVERY_MS)
    socket.typing('c2')
    expect(sent).toHaveLength(3)
  })
})
