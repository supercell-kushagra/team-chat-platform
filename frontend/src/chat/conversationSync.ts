import type { Changes, Message, MessagePage } from '../api/chat'
import { isTransient } from '../api/client'
import { mergeMessages } from './messageStore'

/** How long a missing change number may be late before we fetch it (events can overtake each other). */
export const GAP_GRACE_MS = 1000

/** A fetch that got no answer is tried again after this long. */
export const FETCH_AGAIN_MS = 5000

export type SyncSource = {
  latest: () => Promise<MessagePage>
  changesAfter: (after: number) => Promise<Changes>
  /** The page that ends just before this message. */
  before: (seq: number) => Promise<MessagePage>
}

export type SyncView = { messages: Message[]; hasMore: boolean; loaded: boolean }

/**
 * Keeps one open conversation in step with the server (PRD 5.2, 5.3, 5.5; ARCHITECTURE §6).
 *
 * Three separate things are tracked:
 * - What we know: every message received, in its newest known version (mergeMessages).
 * - What is shown: all of that, from the oldest loaded page on, whatever order it arrives in. Someone
 *   may change a message older than that. Showing it would put it above a hole, and "load older" would
 *   go on from there, so the messages in between would never appear. It shows with its own page.
 * - The cursor: the change number up to which *every* change has been applied. Only contiguous
 *   change numbers move it. A number beyond cursor + 1 means something is missing: if it hasn't
 *   turned up within GAP_GRACE_MS, fetch everything after the cursor.
 *
 * Duplicates and old events are harmless: a change at or below the cursor is ignored, and the merge
 * never lets an older copy replace a newer one.
 */
export class ConversationSync {
  private known: Message[] = []
  /** Every message from this number on is loaded. 0: there is nothing older. */
  private loadedFrom = 0
  private loaded = false
  /** Every change up to here is applied. null until the first page has loaded. */
  private cursor: number | null = null
  /** Changes received beyond the cursor, waiting for the ones before them. */
  private readonly ahead = new Map<number, Message>()
  private gapTimer: ReturnType<typeof setTimeout> | null = null
  private againTimer: ReturnType<typeof setTimeout> | null = null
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
    return this.fetch(() => this.reload(false))
  }

  /**
   * The live connection is (again) ready: fetch whatever was missed while it wasn't. Also safe to
   * call at any time to pull the latest changes.
   */
  resync(): Promise<void> {
    return this.fetch(() => (this.cursor === null ? this.reload(false) : this.catchUp()))
  }

  /**
   * A message from the server in any form: live event, catch-up row, or the response to this user's
   * own send or edit. Each is the message's state as of its change number, so all are applied alike.
   */
  receive(message: Message) {
    if (this.stopped) return
    this.known = mergeMessages(this.known, [message])
    this.emit()
    if (this.cursor !== null && message.changeSeq <= this.cursor) return
    this.ahead.set(message.changeSeq, message)
    this.advance()
  }

  /** The page before the oldest one shown. Doesn't touch the cursor: old pages aren't changes. */
  async loadOlder(): Promise<void> {
    const from = this.loadedFrom
    if (from === 0) return
    const page = await this.source.before(from)
    // Asked twice, or everything was reloaded meanwhile: this page no longer continues what is shown.
    if (this.stopped || from !== this.loadedFrom) return
    this.known = mergeMessages(this.known, page.messages)
    this.loadedFrom = startOf(page)
    this.emit()
  }

  stop() {
    this.stopped = true
    if (this.gapTimer) clearTimeout(this.gapTimer)
    if (this.againTimer) clearTimeout(this.againTimer)
    this.gapTimer = null
    this.againTimer = null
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
    if (this.againTimer) clearTimeout(this.againTimer)
    this.againTimer = null
    try {
      await work()
    } catch (error) {
      if (!this.stopped) this.onError(error)
      // What we came for is still missing, and there may be no later event that shows it.
      if (!this.stopped && isTransient(error)) {
        this.againTimer = setTimeout(() => {
          this.againTimer = null
          void this.resync()
        }, FETCH_AGAIN_MS)
      }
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

  /**
   * Replaces everything with the latest page. `forget`: the cursor was no use to the server, so what it
   * covered is dropped too, and only events beyond it count.
   */
  private async reload(forget: boolean) {
    const page = await this.source.latest()
    if (this.stopped) return
    // The server read the page a moment ago. Whatever is newer has come in since, and stays.
    const newer = (forget ? [...this.ahead.values()] : this.known).filter((m) => m.changeSeq > page.lastChangeSeq)
    this.known = mergeMessages(page.messages, newer)
    this.loadedFrom = startOf(page)
    this.cursor = forget ? page.lastChangeSeq : Math.max(this.cursor ?? 0, page.lastChangeSeq)
    this.loaded = true
    this.emit()
  }

  private async catchUp() {
    const after = this.cursor ?? 0
    const changes = await this.source.changesAfter(after)
    if (this.stopped) return
    if (changes.reset) {
      await this.reload(true)
      return
    }
    // Rows go straight to the screen, not through receive(): a message edited twice comes back once,
    // so some change numbers have no row. Counted one by one they would look like a gap forever.
    // The server's cursor covers them.
    this.known = mergeMessages(this.known, changes.messages)
    this.cursor = Math.max(this.cursor ?? 0, changes.lastChangeSeq)
    this.emit()
  }

  private emit() {
    this.onView({
      messages: this.known.filter((m) => m.seq >= this.loadedFrom),
      hasMore: this.loadedFrom > 0,
      loaded: this.loaded,
    })
  }
}

/** The number from which everything is loaded once this page is: 0 if it is the oldest one. */
function startOf(page: MessagePage): number {
  return page.hasMore ? page.messages[0].seq : 0
}
