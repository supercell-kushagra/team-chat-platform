import type { Conversation, Message } from '../api/chat'

/** How long to wait before reloading counts that may be wrong: most missing events arrive by themselves. */
export const REFRESH_DELAY_MS = 1000

type State = {
  /** The sidebar response this is based on: its newest message number, and the unread count up to there. */
  snapshotSeq: number
  base: number
  lastReadSeq: number
  /** Messages after the snapshot, by number: whether each counts as unread, as of which change. */
  live: Map<number, { changeSeq: number; counts: boolean }>
}

/**
 * Unread counts for the sidebar (PRD 3.7, ARCHITECTURE §7): the server's count when the sidebar was
 * loaded, plus what has arrived live since. Messages are kept by number, not just counted, so an event
 * that arrives twice or out of order can't be counted wrongly.
 *
 * Some things can't be worked out here: an event that never arrives, or an older unread message being
 * deleted. Then it asks for a reload instead of guessing.
 */
export class UnreadTracker {
  private readonly states = new Map<string, State>()
  private readonly userId: string
  private readonly onChange: (counts: Map<string, number>) => void
  private requestRefresh: () => void = () => {}
  private timer: ReturnType<typeof setTimeout> | null = null
  private stale = false

  constructor(userId: string, onChange: (counts: Map<string, number>) => void) {
    this.userId = userId
    this.onChange = onChange
  }

  start(requestRefresh: () => void) {
    this.requestRefresh = requestRefresh
  }

  stop() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.requestRefresh = () => {}
  }

  /** A sidebar response. Live events that arrived while it was on its way are kept. */
  load(conversations: Conversation[]) {
    const listed = new Set(conversations.map((c) => c.id))
    for (const id of this.states.keys()) if (!listed.has(id)) this.states.delete(id)
    for (const c of conversations) {
      const before = this.states.get(c.id)
      if (before && before.snapshotSeq > c.lastMessageSeq) continue // an older response overtaken by a newer one
      const lastReadSeq = Math.max(c.lastReadSeq ?? 0, before?.lastReadSeq ?? 0)
      this.states.set(c.id, {
        snapshotSeq: c.lastMessageSeq,
        base: lastReadSeq >= c.lastMessageSeq ? 0 : (c.unreadCount ?? 0),
        lastReadSeq,
        live: new Map([...(before?.live ?? [])].filter(([seq]) => seq > c.lastMessageSeq)),
      })
    }
    this.stale = false
    this.changed()
  }

  /** A live message event: sent, edited or deleted. */
  message(m: Message) {
    const state = this.states.get(m.conversationId)
    if (!state) return // not in the sidebar yet; the page reloads it
    const mine = m.senderId === this.userId
    if (m.seq > state.snapshotSeq) {
      const known = state.live.get(m.seq)
      if (!known || m.changeSeq > known.changeSeq) {
        state.live.set(m.seq, { changeSeq: m.changeSeq, counts: !mine && !m.deleted })
      }
      // The server does the same: sending marks everything before it as read.
      if (mine) this.moveRead(state, m.seq)
    } else if (m.deleted && !mine && m.seq > state.lastReadSeq) {
      this.stale = true
    }
    this.changed()
  }

  /** This user read up to `seq`, here or in another tab. */
  read(conversationId: string, seq: number) {
    const state = this.states.get(conversationId)
    if (!state) return
    this.moveRead(state, seq)
    this.changed()
  }

  private moveRead(state: State, seq: number) {
    if (seq <= state.lastReadSeq) return
    state.lastReadSeq = seq
    if (seq >= state.snapshotSeq) state.base = 0
    else if (state.base > 0) this.stale = true // how many of them were before seq is unknown
  }

  private changed() {
    const counts = new Map<string, number>()
    for (const [id, state] of this.states) {
      const live = [...state.live].filter(([seq, m]) => m.counts && seq > state.lastReadSeq).length
      counts.set(id, state.base + live)
    }
    this.onChange(counts)
    if (this.needsRefresh() && !this.timer) {
      this.timer = setTimeout(() => {
        this.timer = null
        if (this.needsRefresh()) this.requestRefresh()
      }, REFRESH_DELAY_MS)
    }
  }

  /** Numbers have no gaps, so fewer live messages than numbers since the snapshot means one is missing. */
  private needsRefresh(): boolean {
    return (
      this.stale ||
      [...this.states.values()].some((s) => s.live.size > 0 && Math.max(...s.live.keys()) - s.snapshotSeq > s.live.size)
    )
  }
}
