import type { Message } from '../api/chat'

/**
 * Merges messages from any source (a history page, a send response, later live events) into one
 * list ordered by the server's number. A message seen twice keeps whichever copy has the higher
 * change number, so an older copy can never undo an edit or a delete (PRD 5.2, 5.3).
 */
export function mergeMessages(current: Message[], incoming: Message[]): Message[] {
  const bySeq = new Map<number, Message>()
  for (const m of current) bySeq.set(m.seq, m)
  for (const m of incoming) {
    const existing = bySeq.get(m.seq)
    if (!existing || m.changeSeq > existing.changeSeq) bySeq.set(m.seq, m)
  }
  return [...bySeq.values()].sort((a, b) => a.seq - b.seq)
}
