import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { backoffDelay, LiveSocket, RESYNC_SPREAD_MS, type LiveEvent } from './liveSocket'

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

describe('resync', () => {
  let server: { onmessage?: (message: { data: string }) => void; close: () => void }
  let heard: LiveEvent[]
  let socket: LiveSocket

  beforeEach(() => {
    vi.useFakeTimers()
    vi.stubGlobal('window', { location: { protocol: 'http:', host: 'test' } })
    vi.stubGlobal(
      'WebSocket',
      function () {
        server = { close: () => {} }
        return server
      },
    )
    heard = []
    socket = new LiveSocket('w1', { checkAccess: async () => 'retry', onStatus: () => {}, onStopped: () => {} })
    socket.subscribe((event) => heard.push(event))
    socket.connect()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('tells subscribers to catch up once, within the spread, however many resyncs arrive', () => {
    server.onmessage?.({ data: '{"type":"resync"}' })
    server.onmessage?.({ data: '{"type":"resync"}' })
    vi.advanceTimersByTime(RESYNC_SPREAD_MS)
    expect(heard).toEqual([{ kind: 'ready' }])
  })

  it('is dropped when the socket is closed first', () => {
    server.onmessage?.({ data: '{"type":"resync"}' })
    socket.close()
    vi.advanceTimersByTime(RESYNC_SPREAD_MS)
    expect(heard).toEqual([])
  })
})
