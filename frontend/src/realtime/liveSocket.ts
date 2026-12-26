import type { Message } from '../api/chat'

/** Server-to-client frames (ARCHITECTURE §6; formats recorded in the handbook). */
export type Frame =
  | { type: 'ready' }
  | { type: 'resync' }
  | { type: 'ping' }
  | { type: 'read.updated'; data: { conversationId: string; lastReadSeq: number } }
  | { type: 'presence'; data: { userId: string; online: boolean } }
  | { type: 'typing'; data: { conversationId: string; userId: string } }
  | { type: 'message'; data: Message }
  | { type: 'workspace.removed'; data: { workspaceId: string } }

export type LiveStatus = 'connecting' | 'live' | 'offline'

/** What subscribers hear: catch up now (connected, or told to resync), or a frame. */
export type LiveEvent = { kind: 'ready' } | { kind: 'frame'; frame: Frame }

/** Close code the server uses when the sign-in session has ended. Reconnecting can't help. */
export const SESSION_ENDED = 4401

const MIN_DELAY_MS = 1000
const MAX_DELAY_MS = 30_000

/**
 * Delay before reconnect attempt number `attempt` (0-based): 1 s, 2 s, 4 s … capped at 30 s, then a
 * random point between half of that and all of it. The randomness spreads out the reconnects of
 * every tab that lost the same instance, so they don't all arrive in the same second (PRD 6.2).
 */
export function backoffDelay(attempt: number, random: () => number = Math.random): number {
  const ceiling = Math.min(MAX_DELAY_MS, MIN_DELAY_MS * 2 ** attempt)
  return Math.round(ceiling / 2 + random() * (ceiling / 2))
}

/**
 * A Redis restart makes both instances send `resync` to every tab at the same moment. Each tab waits
 * a random part of this first, so they don't all query the database at once.
 */
export const RESYNC_SPREAD_MS = 2000

/** The server pings every 20 s. This long without one means the connection is dead, whatever the browser says. */
export const PING_TIMEOUT_MS = 50_000

/** "Typing" is sent at most this often while keys are pressed (ARCHITECTURE §8). */
export const TYPING_EVERY_MS = 3000

type Options = {
  /** Called after a connection closed without ever becoming ready: 'stop' ends reconnecting (signed out, removed). */
  checkAccess: () => Promise<'retry' | 'stop'>
  onStatus: (status: LiveStatus) => void
  onStopped: (reason: 'signed-out' | 'no-access') => void
}

/**
 * One WebSocket per tab, for the workspace on screen (ARCHITECTURE §6). Reconnects by itself with
 * backoff and jitter. Subscribers are told `ready` after every (re)connect, which is their cue to
 * catch up: only from that moment is every event delivered to this connection.
 */
export class LiveSocket {
  private socket: WebSocket | null = null
  private attempt = 0
  private timer: ReturnType<typeof setTimeout> | null = null
  private resyncTimer: ReturnType<typeof setTimeout> | null = null
  private watchdog: ReturnType<typeof setTimeout> | null = null
  private lastTyping = { conversationId: '', at: 0 }
  private stopped = false
  /** Whether there was a connection before, so that the next one is a reconnect. */
  private wasLive = false
  private readonly listeners = new Set<(event: LiveEvent) => void>()
  private readonly workspaceId: string
  private readonly options: Options
  status: LiveStatus = 'connecting'

  constructor(workspaceId: string, options: Options) {
    this.workspaceId = workspaceId
    this.options = options
  }

  subscribe(listener: (event: LiveEvent) => void): () => void {
    this.listeners.add(listener)
    return () => this.listeners.delete(listener)
  }

  /** Opens the connection. Also reopens one that was closed (React may mount, unmount and mount again). */
  connect() {
    this.stopped = false
    if (this.socket) return
    this.setStatus(this.attempt === 0 ? 'connecting' : 'offline')
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    // Only counted by the server, to see when many clients lose their connection.
    const reconnect = this.wasLive ? '&reconnect=true' : ''
    const socket = new WebSocket(`${scheme}://${window.location.host}/ws?workspaceId=${encodeURIComponent(this.workspaceId)}${reconnect}`)
    this.socket = socket
    let becameReady = false

    socket.onmessage = (message) => {
      let frame: Frame
      try {
        frame = JSON.parse(String(message.data)) as Frame
      } catch {
        return
      }
      if (frame.type === 'ready') {
        becameReady = true
        this.attempt = 0
        this.wasLive = true
        this.setStatus('live')
        this.watch(socket)
        this.emit({ kind: 'ready' })
      } else if (frame.type === 'ping') {
        // Our heartbeat (ARCHITECTURE §8). An answer, not a timer: hidden tabs' timers are slowed down.
        this.watch(socket)
        socket.send(JSON.stringify({ type: 'heartbeat' }))
      } else if (frame.type === 'resync') {
        // The server may have missed events for us: same cure as after a reconnect.
        this.resyncTimer ??= setTimeout(() => {
          this.resyncTimer = null
          this.emit({ kind: 'ready' })
        }, Math.random() * RESYNC_SPREAD_MS)
      } else {
        this.emit({ kind: 'frame', frame })
      }
    }

    socket.onclose = (event) => {
      if (this.socket !== socket || this.stopped) return
      this.socket = null
      this.clearWatchdog()
      this.setStatus('offline')
      if (event.code === SESSION_ENDED) {
        this.stop('signed-out')
        return
      }
      if (becameReady) {
        this.scheduleReconnect()
        return
      }
      // A refused handshake looks the same as a network error to the browser (code 1006). Ask the
      // REST API whether we still have access before trying again.
      void this.options.checkAccess().then(
        (verdict) => (verdict === 'stop' ? this.stop('no-access') : this.scheduleReconnect()),
        () => this.scheduleReconnect(),
      )
    }
  }

  /** Tells the others in the conversation that the user is typing. Call it on every key press. */
  typing(conversationId: string) {
    const now = Date.now()
    if (this.status !== 'live' || !this.socket) return
    if (this.lastTyping.conversationId === conversationId && now - this.lastTyping.at < TYPING_EVERY_MS) return
    this.lastTyping = { conversationId, at: now }
    this.socket.send(JSON.stringify({ type: 'typing', conversationId }))
  }

  /**
   * After a laptop sleeps or changes network, a connection can be dead without the browser noticing.
   * Its close event may take minutes, so don't wait for it: let go of it and connect again.
   */
  private watch(socket: WebSocket) {
    this.clearWatchdog()
    this.watchdog = setTimeout(() => {
      if (this.socket !== socket) return
      this.socket = null
      socket.close()
      this.setStatus('offline')
      this.scheduleReconnect()
    }, PING_TIMEOUT_MS)
  }

  private clearWatchdog() {
    if (this.watchdog) clearTimeout(this.watchdog)
    this.watchdog = null
  }

  /** Try now instead of waiting out the backoff (e.g. the browser says it's back online). */
  reconnectNow() {
    if (this.stopped || this.socket) return
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.connect()
  }

  // A pending reconnect timer calls connect() only while not stopped: close() clears it.

  close() {
    this.stopped = true
    this.wasLive = false
    if (this.timer) clearTimeout(this.timer)
    if (this.resyncTimer) clearTimeout(this.resyncTimer)
    this.resyncTimer = null
    this.clearWatchdog()
    const socket = this.socket
    this.socket = null
    socket?.close(1000)
  }

  private stop(reason: 'signed-out' | 'no-access') {
    this.close()
    this.options.onStopped(reason)
  }

  private scheduleReconnect() {
    if (this.stopped) return
    const delay = backoffDelay(this.attempt)
    this.attempt += 1
    this.timer = setTimeout(() => {
      this.timer = null
      this.connect()
    }, delay)
  }

  private setStatus(status: LiveStatus) {
    this.status = status
    this.options.onStatus(status)
  }

  private emit(event: LiveEvent) {
    for (const listener of this.listeners) listener(event)
  }
}
