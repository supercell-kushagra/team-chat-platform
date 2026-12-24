import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Conversation, Message } from '../api/chat'
import { REFRESH_DELAY_MS, UnreadTracker } from './unreadTracker'

const ME = 'me'
const conversation = (lastMessageSeq: number, lastReadSeq: number, unreadCount: number) =>
  ({ id: 'c', lastMessageSeq, lastReadSeq, unreadCount }) as Conversation
const message = (seq: number, over: Partial<Message> = {}) =>
  ({ conversationId: 'c', seq, changeSeq: seq, senderId: 'other', deleted: false, ...over }) as Message

describe('UnreadTracker', () => {
  let count: number | undefined
  let refreshes: number
  let tracker: UnreadTracker

  beforeEach(() => {
    vi.useFakeTimers()
    refreshes = 0
    tracker = new UnreadTracker(ME, (counts) => (count = counts.get('c')))
    tracker.start(() => refreshes++)
    tracker.load([conversation(10, 8, 2)])
  })
  afterEach(() => vi.useRealTimers())

  const settle = () => vi.advanceTimersByTime(REFRESH_DELAY_MS)

  it('adds live messages to the loaded count, each once and in any order', () => {
    tracker.message(message(12))
    tracker.message(message(11))
    tracker.message(message(11))
    expect(count).toBe(4)
    settle()
    expect(refreshes).toBe(0)
  })

  it('does not count a message the loaded count already includes', () => {
    tracker.message(message(10))
    expect(count).toBe(2)
  })

  it('does not count an edit as a new message', () => {
    tracker.message(message(11))
    tracker.message(message(11, { changeSeq: 12 }))
    tracker.message(message(9, { changeSeq: 13 }))
    expect(count).toBe(3)
  })

  it('stops counting a deleted message, even if the original arrives after the delete', () => {
    tracker.message(message(11, { changeSeq: 12, deleted: true }))
    tracker.message(message(11))
    expect(count).toBe(2)
  })

  it('reloads when an older unread message is deleted, but not a read one', () => {
    tracker.message(message(5, { changeSeq: 11, deleted: true }))
    settle()
    expect(refreshes).toBe(0)
    tracker.message(message(9, { changeSeq: 12, deleted: true }))
    settle()
    expect(refreshes).toBe(1)
  })

  it('clears when read here or in another tab, and never goes back', () => {
    tracker.message(message(11))
    tracker.read('c', 11)
    expect(count).toBe(0)
    tracker.read('c', 9)
    expect(count).toBe(0)
    tracker.message(message(12))
    expect(count).toBe(1)
  })

  it('treats my own message, sent from any tab, as reading up to it', () => {
    tracker.message(message(11, { senderId: ME }))
    expect(count).toBe(0)
  })

  it('reloads when a number stays missing', () => {
    tracker.message(message(12))
    settle()
    expect(refreshes).toBe(1)
    tracker.load([conversation(12, 8, 4)])
    expect(count).toBe(4)
    settle()
    expect(refreshes).toBe(1)
  })

  it('keeps events that arrived while the sidebar was loading, and ignores an overtaken response', () => {
    tracker.message(message(11))
    tracker.message(message(12))
    tracker.load([conversation(11, 8, 3)])
    expect(count).toBe(4)
    tracker.load([conversation(9, 8, 1)])
    expect(count).toBe(4)
  })

  it('does not bring back a count that was read while the sidebar was loading', () => {
    tracker.read('c', 10)
    tracker.load([conversation(10, 8, 2)])
    expect(count).toBe(0)
  })
})
