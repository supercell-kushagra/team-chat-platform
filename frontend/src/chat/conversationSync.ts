import type { Changes, Message, MessagePage } from '../api/chat'
import { mergeMessages } from './messageStore'

/** How long a missing change number may be late before we fetch it (events can overtake each other). */
export const GAP_GRACE_MS = 1000

export type SyncSource = {
  latest: () => Promise<MessagePage>
  changesAfter: (after: number) => Promise<Changes>
}

export type SyncView = { messages: Message[]; hasMore: boolean; loaded: boolean }

/**
 * Keeps one open conversation in step with the server (PRD 5.2, 5.3, 5.5; ARCHITECTURE §6).
 *
 * Two separate things are tracked:
 * - What is shown: every message we have, in its newest known version (mergeMessages). Anything the
 *   server sends is shown at once, whatever order it arrives in.
 * - The cursor: the change number up to which *every* change has been applied. Only contiguous
 *   change numbers move it. A number beyond cursor + 1 means something is missing: if it hasn't
 *   turned up within GAP_GRACE_MS, fetch everything after the cursor.
 *
 * Duplicates and old events are harmless: a change at or below the cursor is ignored, and the merge
 * never lets an older copy replace a newer one.
 */
export class ConversationSync {
  private messages: Message[] = []
  private hasMore = false
  private loaded = false
  /** Every change up to here is applied. null until the first page has loaded. */
  private cursor: number | null = null
  /** Changes received beyond the cursor, waiting for the ones before them. */
  private readonly ahead = new Map<number, Message>()
  private gapTimer: ReturnType<typeof setTimeout> | null = null
  private fetching = false
  private fetchAgain = false
  private stopped = false
  private readonly source: SyncSource
  private readonly onView: (view: SyncView) => void
  private readonly onError: (error: unknown) => void

  constructor(source: SyncSource, onView: (view: SyncView) => void, onError: (error: unknown) => void) {
    this.source = source
    this.onView = onView
    this.onError = onError
  }

  /** Loads the latest page. */
  start(): Promise<void> {
    return this.fetch(() => this.reload())
  }

  /**
   * The live connection is (again) ready: fetch whatever was missed while it wasn't. Also safe to
   * call at any time to pull the latest changes.
   */
  resync(): Promise<void> {
    return this.fetch(() => (this.cursor === null ? this.reload() : this.catchUp()))
  }

  /**
   * A message from the server in any form: live event, catch-up row, or the response to this user's
   * own send or edit. Each is the message's state as of its change number, so all are applied alike.
   */
  receive(message: Message) {
    if (this.stopped) return
    this.messages = mergeMessages(this.messages, [message])
    this.emit()
    if (this.cursor !== null && message.changeSeq <= this.cursor) return
    this.ahead.set(message.changeSeq, message)
    this.advance()
  }

  /** An older history page ("load older"). Doesn't touch the cursor: old pages aren't changes. */
  addOlder(page: MessagePage) {
    if (this.stopped) return
    this.messages = mergeMessages(this.messages, page.messages)
    this.hasMore = page.hasMore
    this.emit()
  }

  stop() {
    this.stopped = true
    if (this.gapTimer) clearTimeout(this.gapTimer)
    this.gapTimer = null
  }

  /** For tests and diagnostics. */
  get position(): number | null {
    return this.cursor
  }

  private advance() {
    if (this.cursor === null) return
    while (this.ahead.has(this.cursor + 1)) {
      this.ahead.delete(this.cursor + 1)
      this.cursor += 1
    }
    for (const changeSeq of this.ahead.keys()) {
      if (changeSeq <= this.cursor) this.ahead.delete(changeSeq)
    }
    if (this.ahead.size === 0) {
      if (this.gapTimer) clearTimeout(this.gapTimer)
      this.gapTimer = null
    } else if (!this.gapTimer) {
      this.gapTimer = setTimeout(() => {
        this.gapTimer = null
        if (this.ahead.size > 0) void this.resync()
      }, GAP_GRACE_MS)
    }
  }

  /**
   * Runs one fetch at a time. A request made while one is running runs again afterwards, because
   * the running one may have read the server before the thing that prompted the new request (a
   * reconnect, a later gap).
   */
  private async fetch(work: () => Promise<void>): Promise<void> {
    if (this.fetching) {
      this.fetchAgain = true
      return
    }
    this.fetching = true
    try {
      await work()
    } catch (error) {
      if (!this.stopped) this.onError(error)
    } finally {
      this.fetching = false
    }
    if (this.stopped) return
    this.advance()
    if (this.fetchAgain) {
      this.fetchAgain = false
      await this.resync()
    }
  }

  private async reload() {
    const page = await this.source.latest()
    if (this.stopped) return
    // Live events that arrived while loading and are newer than the page stay on screen.
    const newer = [...this.ahead.values()].filter((m) => m.changeSeq > page.lastChangeSeq)
    this.messages = mergeMessages(page.messages, newer)
    this.hasMore = page.hasMore
    this.cursor = page.lastChangeSeq
    this.loaded = true
    this.emit()
  }

  private async catchUp() {
    const after = this.cursor ?? 0
    const changes = await this.source.changesAfter(after)
    if (this.stopped) return
    if (changes.reset) {
      await this.reload()
      return
    }
    // Rows go straight to the screen, not through receive(): a message edited twice comes back once,
    // so some change numbers have no row. Counted one by one they would look like a gap forever.
    // The server's cursor covers them.
    this.messages = mergeMessages(this.messages, changes.messages)
    this.cursor = Math.max(this.cursor ?? 0, changes.lastChangeSeq)
    this.emit()
  }

  private emit() {
    this.onView({ messages: this.messages, hasMore: this.hasMore, loaded: this.loaded })
  }
}
