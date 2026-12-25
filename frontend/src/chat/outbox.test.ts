import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Attachment, Message } from '../api/chat'
import { ApiError } from '../api/client'
import { GIVE_UP_MS, Outbox, Outboxes, RETRY_EVERY_MS, type Pending } from './outbox'

function stored(item: Pending, seq = 1): Message {
  return {
    id: `id-${item.clientMessageId}`,
    conversationId: 'c1',
    seq,
    changeSeq: seq,
    senderId: 'me',
    clientMessageId: item.clientMessageId,
    body: item.body,
    deleted: false,
    createdAt: '2026-12-25T00:00:00Z',
    editedAt: null,
  }
}

const offline = () => new TypeError('Failed to fetch')
const refused = (status: number, text: string, retryAfter: number | null = null) => new ApiError(status, text, { detail: text }, retryAfter)

/** An outbox whose requests the test answers by hand. */
function setup() {
  const requests: { item: Pending; answer: (message?: Message) => Promise<void>; fail: (error: unknown) => Promise<void> }[] = []
  const send = (item: Pending) =>
    new Promise<Message>((resolve, reject) => {
      const settle = async (action: () => void) => {
        action()
        await vi.advanceTimersByTimeAsync(0)
      }
      requests.push({
        item,
        answer: (message = stored(item)) => settle(() => resolve(message)),
        fail: (error) => settle(() => reject(error)),
      })
    })
  const outbox = new Outbox(send)
  let shown: readonly Pending[] = []
  const received: string[] = []
  const show = () => outbox.attach({ onPending: (items) => (shown = items), onStored: (m) => received.push(m.body ?? '') })
  const leave = show()
  return {
    outbox,
    requests,
    received,
    show,
    leave,
    sent: () => requests.map((r) => r.item.body),
    pending: () => shown.map((p) => `${p.body}: ${p.error ?? p.state}`),
    id: (body: string) => shown.find((p) => p.body === body)!.clientMessageId,
  }
}

describe('Outbox', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('sends one message at a time, in the order they were written', async () => {
    const t = setup()
    for (const body of ['one', 'two', 'three']) t.outbox.add(body, [])
    expect(t.sent()).toEqual(['one'])
    expect(t.pending()).toEqual(['one: sending', 'two: sending', 'three: sending'])

    await t.requests[0].answer()
    expect(t.sent()).toEqual(['one', 'two'])
    await t.requests[1].answer()
    await t.requests[2].answer()
    expect(t.received).toEqual(['one', 'two', 'three'])
    expect(t.pending()).toEqual([])
  })

  it('keeps the order when the connection comes back', async () => {
    const t = setup()
    for (const body of ['one', 'two', 'three']) t.outbox.add(body, [])
    await t.requests[0].fail(offline())
    await vi.advanceTimersByTimeAsync(RETRY_EVERY_MS - 1)
    expect(t.sent()).toEqual(['one'])

    t.outbox.resume() // reconnected: at once, not at the next retry
    expect(t.sent()).toEqual(['one', 'one'])
    await t.requests[1].answer()
    await t.requests[2].answer()
    await t.requests[3].answer()
    expect(t.received).toEqual(['one', 'two', 'three'])
    await vi.advanceTimersByTimeAsync(GIVE_UP_MS)
    expect(t.requests).toHaveLength(4) // the retry that was planned is off
  })

  it('retries by itself with the same ID while there is no answer', async () => {
    const t = setup()
    t.outbox.add('hello', [])
    await t.requests[0].fail(offline())
    await vi.advanceTimersByTimeAsync(RETRY_EVERY_MS)
    await t.requests[1].fail(refused(503, 'Service Unavailable'))
    await vi.advanceTimersByTimeAsync(RETRY_EVERY_MS)
    expect(t.pending()).toEqual(['hello: sending'])
    expect(new Set(t.requests.map((r) => r.item.clientMessageId)).size).toBe(1)
    await t.requests[2].answer()
    expect(t.pending()).toEqual([])
  })

  it('goes on to the next message when one is refused', async () => {
    const t = setup()
    t.outbox.add('too fast', [])
    t.outbox.add('next', [])
    await t.requests[0].fail(refused(429, 'Too many requests', 4))
    expect(t.pending()).toEqual(['too fast: Slow down: try again in 4 s', 'next: sending'])
    expect(t.sent()).toEqual(['too fast', 'next'])
    await t.requests[1].fail(refused(409, 'This channel is archived and read-only'))
    expect(t.pending()).toEqual(['too fast: Slow down: try again in 4 s', 'next: This channel is archived and read-only'])
  })

  it('gives up a minute after the message was written, even if the request never ends', async () => {
    const t = setup()
    t.outbox.add('no answer', [])
    await vi.advanceTimersByTimeAsync(20_000)
    t.outbox.add('next', [])
    await vi.advanceTimersByTimeAsync(GIVE_UP_MS - 20_000 - 1)
    expect(t.pending()).toEqual(['no answer: sending', 'next: sending'])

    await vi.advanceTimersByTimeAsync(1)
    expect(t.pending()).toEqual(['no answer: Not sent: check your connection', 'next: sending'])
    expect(t.sent()).toEqual(['no answer', 'next']) // the next one doesn't wait any longer
    await t.requests[1].answer()

    // The first request was only slow: the message is stored after all.
    await t.requests[0].answer()
    expect(t.received).toEqual(['next', 'no answer'])
    expect(t.pending()).toEqual([])
  })

  it('gives a message another minute when the user retries it, and keeps its place', async () => {
    const t = setup()
    t.outbox.add('one', [])
    await t.requests[0].fail(refused(429, 'Too many requests'))
    t.outbox.add('two', [])
    t.outbox.add('three', [])
    t.outbox.retry(t.id('one'))
    expect(t.pending()).toEqual(['one: sending', 'two: sending', 'three: sending'])
    await t.requests[1].answer() // "two" was already on its way
    expect(t.sent()).toEqual(['one', 'two', 'one'])
    expect(t.requests[2].item.clientMessageId).toBe(t.requests[0].item.clientMessageId)

    await vi.advanceTimersByTimeAsync(GIVE_UP_MS - 1)
    expect(t.pending()[0]).toBe('one: sending')
    await vi.advanceTimersByTimeAsync(1)
    expect(t.pending()[0]).toBe('one: Not sent: check your connection')
  })

  it('an answer to an earlier attempt does not disturb a newer one', async () => {
    const t = setup()
    t.outbox.add('hello', [])
    await vi.advanceTimersByTimeAsync(GIVE_UP_MS)
    t.outbox.retry(t.id('hello'))
    t.outbox.add('next', [])
    await t.requests[0].fail(offline()) // the first attempt ends only now
    expect(t.pending()).toEqual(['hello: sending', 'next: sending'])
    expect(t.sent()).toEqual(['hello', 'hello'])
    await t.requests[1].answer()
    expect(t.sent()).toEqual(['hello', 'hello', 'next'])
  })

  it('a message seen in the conversation is stored, whatever its request says', async () => {
    const t = setup()
    t.outbox.add('one', [])
    t.outbox.add('two', [])
    t.outbox.confirm([stored(t.requests[0].item)]) // its live event overtook the answer
    expect(t.pending()).toEqual(['two: sending'])
    expect(t.sent()).toEqual(['one', 'two'])
    await t.requests[0].fail(offline())
    expect(t.pending()).toEqual(['two: sending'])
  })

  it('forgets a message the user discards', async () => {
    const t = setup()
    t.outbox.add('one', [{ id: 'f1' } as Attachment])
    await t.requests[0].fail(refused(400, 'A file is no longer available. Attach it again'))
    t.outbox.discard(t.id('one'))
    expect(t.pending()).toEqual([])
    await vi.advanceTimersByTimeAsync(GIVE_UP_MS)
    expect(t.requests).toHaveLength(1)
  })

  it('goes on sending while another conversation is open, and shows what is left on return', async () => {
    const t = setup()
    t.outbox.add('one', [])
    t.outbox.add('two', [])
    t.leave()
    await t.requests[0].fail(offline())
    await vi.advanceTimersByTimeAsync(RETRY_EVERY_MS)
    await t.requests[1].answer()
    expect(t.sent()).toEqual(['one', 'one', 'two'])
    expect(t.received).toEqual([]) // nobody is looking; opening the conversation loads it

    t.show()
    expect(t.pending()).toEqual(['two: sending'])
    await t.requests[2].answer()
    expect(t.received).toEqual(['two'])
  })

  it('sends nothing more once cleared, but can be used again', async () => {
    const t = setup()
    t.outbox.add('one', [])
    await t.requests[0].fail(offline())
    t.outbox.clear()
    expect(t.pending()).toEqual([])
    await vi.advanceTimersByTimeAsync(GIVE_UP_MS)
    expect(t.requests).toHaveLength(1)
    t.outbox.add('two', [])
    expect(t.sent()).toEqual(['one', 'two'])
  })
})

describe('Outboxes', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('keeps one per conversation: they do not wait for each other', async () => {
    const sent: string[] = []
    const outboxes = new Outboxes((conversationId, item) => {
      sent.push(`${conversationId} ${item.body}`)
      return Promise.reject(offline())
    })
    outboxes.of('a').add('one', [])
    outboxes.of('b').add('two', [])
    expect(outboxes.of('a')).toBe(outboxes.of('a'))
    expect(sent).toEqual(['a one', 'b two'])

    await vi.advanceTimersByTimeAsync(0)
    outboxes.resume()
    expect(sent).toEqual(['a one', 'b two', 'a one', 'b two'])
    await vi.advanceTimersByTimeAsync(0)
    outboxes.clear()
    await vi.advanceTimersByTimeAsync(GIVE_UP_MS)
    expect(sent).toHaveLength(4)
  })
})
