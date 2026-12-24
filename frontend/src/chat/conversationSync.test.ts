import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Changes, Message, MessagePage } from '../api/chat'
import { ConversationSync, GAP_GRACE_MS, type SyncView } from './conversationSync'

function msg(seq: number, changeSeq: number, body: string | null = `m${seq}`): Message {
  return {
    id: `id-${seq}`,
    conversationId: 'c1',
    seq,
    changeSeq,
    senderId: 'u1',
    clientMessageId: `client-${seq}`,
    body,
    deleted: body === null,
    createdAt: '2026-12-24T00:00:00Z',
    editedAt: null,
  }
}

/** A fake server whose answers the test controls, recording what was asked. */
function fakeServer() {
  const calls: string[] = []
  let page: MessagePage = { messages: [], hasMore: false, lastChangeSeq: 0 }
  let changes: (after: number) => Changes = (after) => ({ messages: [], lastChangeSeq: after, reset: false })
  return {
    calls,
    setPage: (p: MessagePage) => (page = p),
    setChanges: (f: (after: number) => Changes) => (changes = f),
    source: {
      latest: async () => {
        calls.push('latest')
        return page
      },
      changesAfter: async (after: number) => {
        calls.push(`after ${after}`)
        return changes(after)
      },
    },
  }
}

function setup(page: MessagePage) {
  const server = fakeServer()
  server.setPage(page)
  let view: SyncView = { messages: [], hasMore: false, loaded: false }
  const errors: unknown[] = []
  const sync = new ConversationSync(server.source, (v) => (view = v), (e) => errors.push(e))
  return { server, sync, errors, view: () => view, shown: () => view.messages.map((m) => `${m.seq}:${m.body}`) }
}

describe('ConversationSync', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('starts from the latest page and its cursor', async () => {
    const t = setup({ messages: [msg(1, 1), msg(2, 2)], hasMore: true, lastChangeSeq: 2 })
    await t.sync.start()
    expect(t.shown()).toEqual(['1:m1', '2:m2'])
    expect(t.view().hasMore).toBe(true)
    expect(t.sync.position).toBe(2)
  })

  it('applies the next change in order and moves the cursor', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    t.sync.receive(msg(2, 2))
    expect(t.shown()).toEqual(['1:m1', '2:m2'])
    expect(t.sync.position).toBe(2)
    expect(t.server.calls).toEqual(['latest'])
  })

  it('ignores a duplicate or an old event (exactly once on screen)', async () => {
    const t = setup({ messages: [msg(1, 3, 'edited')], hasMore: false, lastChangeSeq: 3 })
    await t.sync.start()
    t.sync.receive(msg(1, 3, 'edited')) // the same event twice
    t.sync.receive(msg(1, 1, 'original')) // an old copy arriving late must not undo the edit
    expect(t.shown()).toEqual(['1:edited'])
    expect(t.sync.position).toBe(3)
  })

  it('shows an event that overtook another at once, and fetches nothing if the missing one turns up in time', async () => {
    const t = setup({ messages: [], hasMore: false, lastChangeSeq: 0 })
    await t.sync.start()
    t.sync.receive(msg(2, 2))
    expect(t.shown()).toEqual(['2:m2'])
    expect(t.sync.position).toBe(0)

    t.sync.receive(msg(1, 1))
    expect(t.shown()).toEqual(['1:m1', '2:m2'])
    expect(t.sync.position).toBe(2)
    await vi.advanceTimersByTimeAsync(GAP_GRACE_MS * 2)
    expect(t.server.calls).toEqual(['latest'])
  })

  it('fetches the missing changes when a gap lasts longer than the grace period', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    t.server.setChanges(() => ({ messages: [msg(2, 2), msg(3, 3), msg(4, 4)], lastChangeSeq: 4, reset: false }))

    t.sync.receive(msg(4, 4))
    await vi.advanceTimersByTimeAsync(GAP_GRACE_MS - 1)
    expect(t.server.calls).toEqual(['latest'])
    await vi.advanceTimersByTimeAsync(1)

    expect(t.server.calls).toEqual(['latest', 'after 1'])
    expect(t.shown()).toEqual(['1:m1', '2:m2', '3:m3', '4:m4'])
    expect(t.sync.position).toBe(4)
  })

  it('does not mistake a superseded change number for a gap after catch-up', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    // Change 2: new message 2. Change 3: an edit of message 1. Change 4: message 1 edited again.
    // Message 1 comes back once, at 4, so no row carries number 3.
    t.server.setChanges(() => ({ messages: [msg(2, 2), msg(1, 4, 'second edit')], lastChangeSeq: 4, reset: false }))

    await t.sync.resync()
    await vi.advanceTimersByTimeAsync(GAP_GRACE_MS * 3)

    expect(t.shown()).toEqual(['1:second edit', '2:m2'])
    expect(t.sync.position).toBe(4)
    expect(t.server.calls).toEqual(['latest', 'after 1'])
  })

  it('applies deletes and edits from catch-up over what is shown', async () => {
    const t = setup({ messages: [msg(1, 1), msg(2, 2)], hasMore: false, lastChangeSeq: 2 })
    await t.sync.start()
    t.server.setChanges(() => ({ messages: [msg(1, 3, 'fixed'), msg(2, 4, null)], lastChangeSeq: 4, reset: false }))
    await t.sync.resync()
    expect(t.shown()).toEqual(['1:fixed', '2:null'])
    expect(t.view().messages[1].deleted).toBe(true)
  })

  it('on reconnect, catches up from the cursor', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    t.server.setChanges(() => ({ messages: [msg(2, 2)], lastChangeSeq: 2, reset: false }))
    await t.sync.resync()
    expect(t.server.calls).toEqual(['latest', 'after 1'])
    expect(t.shown()).toEqual(['1:m1', '2:m2'])
  })

  it('reloads the latest page when the server says it is too far behind', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    t.server.setChanges(() => ({ messages: [], lastChangeSeq: 700, reset: true }))
    t.server.setPage({ messages: [msg(650, 699), msg(651, 700)], hasMore: true, lastChangeSeq: 700 })

    await t.sync.resync()

    expect(t.server.calls).toEqual(['latest', 'after 1', 'latest'])
    expect(t.shown()).toEqual(['650:m650', '651:m651'])
    expect(t.sync.position).toBe(700)
  })

  it('keeps events that arrive while the first page loads, and drops those the page already has', async () => {
    const t = setup({ messages: [msg(1, 1), msg(2, 2)], hasMore: false, lastChangeSeq: 2 })
    const loading = t.sync.start()
    t.sync.receive(msg(2, 2)) // already in the page
    t.sync.receive(msg(3, 3)) // newer than the page
    await loading
    expect(t.shown()).toEqual(['1:m1', '2:m2', '3:m3'])
    expect(t.sync.position).toBe(3)
  })

  it('fetches again when a resync is asked for while a fetch is running', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    let answer = 1
    t.server.setChanges((after) => ({ messages: [], lastChangeSeq: Math.max(after, answer++), reset: false }))
    const first = t.sync.resync()
    const second = t.sync.resync() // e.g. the socket reconnected while catch-up was in flight
    await first
    await second
    expect(t.server.calls).toEqual(['latest', 'after 1', 'after 1'])
  })

  it('reports a failed fetch and tries the gap again later', async () => {
    const t = setup({ messages: [msg(1, 1)], hasMore: false, lastChangeSeq: 1 })
    await t.sync.start()
    let fail = true
    t.server.setChanges(() => {
      if (fail) throw new Error('offline')
      return { messages: [msg(2, 2)], lastChangeSeq: 3, reset: false }
    })

    t.sync.receive(msg(3, 3))
    await vi.advanceTimersByTimeAsync(GAP_GRACE_MS)
    expect(t.errors).toHaveLength(1)
    expect(t.sync.position).toBe(1)

    fail = false
    await vi.advanceTimersByTimeAsync(GAP_GRACE_MS)
    expect(t.sync.position).toBe(3)
    expect(t.shown()).toEqual(['1:m1', '2:m2', '3:m3'])
  })

  it('does nothing after stop', async () => {
    const t = setup({ messages: [], hasMore: false, lastChangeSeq: 0 })
    await t.sync.start()
    t.sync.stop()
    t.sync.receive(msg(5, 5))
    await vi.advanceTimersByTimeAsync(GAP_GRACE_MS * 2)
    expect(t.shown()).toEqual([])
    expect(t.server.calls).toEqual(['latest'])
  })
})
