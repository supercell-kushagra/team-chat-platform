import { describe, expect, it } from 'vitest'
import type { Message } from '../api/chat'
import { mergeMessages } from './messageStore'

function msg(seq: number, changeSeq: number, body: string | null): Message {
  return {
    id: `id-${seq}`, conversationId: 'c1', seq, changeSeq, senderId: 'u1', clientMessageId: `client-${seq}`,
    body, deleted: body === null, createdAt: '2026-12-24T00:00:00Z', editedAt: null,
  }
}

describe('mergeMessages', () => {
  it('orders by message number whatever order they arrive in', () => {
    const merged = mergeMessages([msg(3, 3, 'c')], [msg(1, 1, 'a'), msg(2, 2, 'b')])
    expect(merged.map((m) => m.seq)).toEqual([1, 2, 3])
  })

  it('keeps one copy of a message, the one with the higher change number', () => {
    const edited = mergeMessages([msg(1, 1, 'old')], [msg(1, 4, 'new')])
    expect(edited.map((m) => m.body)).toEqual(['new'])
    const stale = mergeMessages(edited, [msg(1, 1, 'old')])
    expect(stale.map((m) => m.body)).toEqual(['new'])
  })

  it('never lets an older copy bring back a deleted message', () => {
    const deleted = mergeMessages([msg(1, 1, 'secret')], [msg(1, 2, null)])
    const afterStale = mergeMessages(deleted, [msg(1, 1, 'secret')])
    expect(afterStale[0].deleted).toBe(true)
    expect(afterStale[0].body).toBeNull()
  })
})
