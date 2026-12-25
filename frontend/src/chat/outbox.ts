import type { Attachment, Message } from '../api/chat'
import { isTransient, type ApiError } from '../api/client'

/** Counted from when the message was written. After that the user decides (PRD 5.7). */
export const GIVE_UP_MS = 60_000

/** How soon to try again when there was no answer. A reconnect tries again at once. */
export const RETRY_EVERY_MS = 3000

/** A message not yet confirmed by the server. */
export type Pending = {
  readonly clientMessageId: string
  readonly body: string
  readonly files: readonly Attachment[]
  readonly state: 'sending' | 'failed'
  readonly error?: string
}

/** The open conversation. */
export type OutboxView = {
  onPending: (items: readonly Pending[]) => void
  onStored: (message: Message) => void
}

const NO_ANSWER = 'Not sent: check your connection'

function failureText(error: unknown): string {
  if (isTransient(error)) return NO_ANSWER
  const { status, retryAfter, message } = error as ApiError
  return status === 429 ? `Slow down: try again in ${retryAfter ?? 'a few'} s` : message
}

/**
 * The messages of one conversation on their way to the server (PRD 5.2, 5.7).
 *
 * One request at a time, in the order they were written. The server numbers messages in the order they
 * reach it, so messages typed offline and then all sent at once would be stored in any order. The next
 * one leaves when the one before it is stored or has failed.
 *
 * The client message ID is chosen once, before the first attempt, and every retry sends the same one. So
 * if an earlier attempt did reach the server, it returns that message instead of storing a second copy.
 */
export class Outbox {
  private items: readonly Pending[] = []
  private readonly deadlines = new Map<string, ReturnType<typeof setTimeout>>()
  /** The request the others are waiting for. */
  private attempt: { readonly clientMessageId: string } | null = null
  private retryTimer: ReturnType<typeof setTimeout> | null = null
  private view: OutboxView | null = null
  private readonly send: (item: Pending) => Promise<Message>

  constructor(send: (item: Pending) => Promise<Message>) {
    this.send = send
  }

  /** Shows this outbox in the open conversation. Returns how to stop that; the sending goes on. */
  attach(view: OutboxView): () => void {
    this.view = view
    view.onPending(this.items)
    return () => {
      if (this.view === view) this.view = null
    }
  }

  add(body: string, files: readonly Attachment[]) {
    const item: Pending = { clientMessageId: crypto.randomUUID(), body, files, state: 'sending' }
    this.update([...this.items, item])
    this.startMinute(item.clientMessageId)
    void this.next()
  }

  /** The user decides to try a failed message again: another minute of automatic retries. */
  retry(clientMessageId: string) {
    this.change(clientMessageId, { state: 'sending', error: undefined })
    this.startMinute(clientMessageId)
    void this.next()
  }

  discard(clientMessageId: string) {
    this.finish(clientMessageId)
  }

  /** The connection is back: don't wait for the next retry. */
  resume() {
    this.stopWaiting()
    void this.next()
  }

  /**
   * Messages the conversation shows. One of ours may be among them before its request is answered, or
   * after that failed: then it is stored, and must not be shown twice.
   */
  confirm(stored: readonly Message[]) {
    if (this.items.length === 0) return
    const ids = new Set(stored.map((m) => m.clientMessageId))
    for (const { clientMessageId } of this.items) {
      if (ids.has(clientMessageId)) this.finish(clientMessageId)
    }
  }

  /** Forgets every message, e.g. because the user signed out. */
  clear() {
    this.stopWaiting()
    this.deadlines.forEach((timer) => clearTimeout(timer))
    this.deadlines.clear()
    this.attempt = null
    this.update([])
  }

  private async next(): Promise<void> {
    if (this.attempt || this.retryTimer) return
    const item = this.items.find((i) => i.state === 'sending')
    if (!item) return
    const { clientMessageId } = item
    const attempt = { clientMessageId }
    this.attempt = attempt
    try {
      const stored = await this.send(item)
      this.view?.onStored(stored)
      this.finish(clientMessageId)
    } catch (error) {
      if (!isTransient(error)) {
        this.fail(clientMessageId, failureText(error))
      } else if (this.attempt === attempt) {
        this.attempt = null
        this.retryTimer = setTimeout(() => this.resume(), RETRY_EVERY_MS)
      }
      // Otherwise its minute was over before this answer, and the others have gone on.
    }
  }

  /** Stored or discarded: nothing more to do for it. */
  private finish(clientMessageId: string) {
    this.stopMinute(clientMessageId)
    if (this.items.some((i) => i.clientMessageId === clientMessageId)) {
      this.update(this.items.filter((i) => i.clientMessageId !== clientMessageId))
    }
    this.release(clientMessageId)
  }

  private fail(clientMessageId: string, error: string) {
    this.stopMinute(clientMessageId)
    this.change(clientMessageId, { state: 'failed', error })
    this.release(clientMessageId)
  }

  /** The others don't wait for this message's request any more, whatever becomes of it. */
  private release(clientMessageId: string) {
    if (this.attempt?.clientMessageId !== clientMessageId) return
    this.attempt = null
    void this.next()
  }

  private startMinute(clientMessageId: string) {
    this.stopMinute(clientMessageId)
    this.deadlines.set(clientMessageId, setTimeout(() => this.fail(clientMessageId, NO_ANSWER), GIVE_UP_MS))
  }

  private stopMinute(clientMessageId: string) {
    clearTimeout(this.deadlines.get(clientMessageId))
    this.deadlines.delete(clientMessageId)
  }

  private stopWaiting() {
    if (this.retryTimer) clearTimeout(this.retryTimer)
    this.retryTimer = null
  }

  private change(clientMessageId: string, change: Partial<Pending>) {
    this.update(this.items.map((i) => (i.clientMessageId === clientMessageId ? { ...i, ...change } : i)))
  }

  private update(items: readonly Pending[]) {
    this.items = items
    this.view?.onPending(items)
  }
}

/** One outbox per conversation. They belong to the workspace page, so switching conversations loses nothing. */
export class Outboxes {
  private readonly byConversation = new Map<string, Outbox>()
  private readonly send: (conversationId: string, item: Pending) => Promise<Message>

  constructor(send: (conversationId: string, item: Pending) => Promise<Message>) {
    this.send = send
  }

  of(conversationId: string): Outbox {
    let outbox = this.byConversation.get(conversationId)
    if (!outbox) {
      outbox = new Outbox((item) => this.send(conversationId, item))
      this.byConversation.set(conversationId, outbox)
    }
    return outbox
  }

  resume() {
    this.byConversation.forEach((outbox) => outbox.resume())
  }

  clear() {
    this.byConversation.forEach((outbox) => outbox.clear())
  }
}
