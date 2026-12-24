import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { ApiError } from '../api/client'
import { chat, conversationLabel, type Attachment, type Conversation, type Member, type Message } from '../api/chat'
import { useAuth } from '../auth/AuthContext'
import type { LiveSocket } from '../realtime/liveSocket'
import { Attachments } from './Attachments'
import { ConversationSync, type SyncView } from './conversationSync'
import { ACCEPTED_TYPES, fileSize, MAX_FILES, refusal } from './files'

/**
 * A message not yet confirmed by the server. "sending" ones are retried by themselves, with the same
 * client message ID, until they are stored or a minute has passed (PRD 5.7).
 */
type Pending = { clientMessageId: string; body: string; files: Attachment[]; since: number; state: 'sending' | 'failed'; error?: string }

/** A file chosen for the message being written. It is uploaded at once; stored is set when that worked. */
type Upload = { key: string; name: string; size: number; stored?: Attachment; error?: string }

const SEND_GIVE_UP_MS = 60_000
const SEND_RETRY_EVERY_MS = 3000

/** "Is typing" disappears this long after the last sign of it (PRD 3.6). */
const TYPING_SHOWN_MS = 5000

/** Messages arriving in a burst are marked read together. */
const MARK_READ_DELAY_MS = 300

function failureText(err: unknown): string {
  if (isTransient(err)) return 'Not sent: check your connection'
  const { status, retryAfter, message } = err as ApiError
  return status === 429 ? `Slow down: try again in ${retryAfter ?? 'a few'} s` : message
}

/** No answer at all, or the proxy saying the app is unavailable: worth trying again. */
function isTransient(err: unknown): boolean {
  return !(err instanceof ApiError) || err.status === 502 || err.status === 503 || err.status === 504
}

function uploadFailureText(err: unknown): string {
  // A proxy's own answers have no text worth showing.
  if (!(err instanceof ApiError) || (isTransient(err) && !err.problem)) return 'not uploaded: check your connection'
  if (err.status === 429) return `slow down: try again in ${err.retryAfter ?? 'a few'} s`
  return err.message
}

type Props = {
  conversationId: string
  live: LiveSocket
  members: Member[]
  isOwner: boolean
  onChanged: () => void
  onRead: (conversationId: string, seq: number) => void
}

export function ConversationView({ conversationId, live, members, isOwner, onChanged, onRead }: Props) {
  const { user } = useAuth()
  const [conversation, setConversation] = useState<Conversation | null>(null)
  const [view, setView] = useState<SyncView>({ messages: [], hasMore: false, loaded: false })
  const [pending, setPending] = useState<Pending[]>([])
  const [draft, setDraft] = useState('')
  const [uploads, setUploads] = useState<Upload[]>([])
  const fileInput = useRef<HTMLInputElement>(null)
  const [error, setError] = useState<string | null>(null)
  const [needsJoin, setNeedsJoin] = useState(false)
  const [editing, setEditing] = useState<{ id: string; body: string } | null>(null)
  const bottomRef = useRef<HTMLDivElement>(null)
  const syncRef = useRef<ConversationSync | null>(null)
  const pendingRef = useRef<Pending[]>([])
  const inFlight = useRef(new Set<string>())

  const [typing, setTyping] = useState<ReadonlySet<string>>(new Set())
  const typingTimers = useRef(new Map<string, number>())

  const names = new Map(members.map((m) => [m.userId, m.displayName]))
  const messages = view.messages

  useEffect(() => {
    pendingRef.current = pending
  }, [pending])

  const updatePending = useCallback((clientMessageId: string, change: (p: Pending) => Pending | null) => {
    setPending((list) =>
      list.flatMap((p) => {
        if (p.clientMessageId !== clientMessageId) return [p]
        const next = change(p)
        return next ? [next] : []
      }),
    )
  }, [])

  /**
   * The client message ID is chosen once, before the first attempt. Every retry sends the same ID,
   * so if an earlier attempt actually reached the server, the server returns that message instead of
   * storing a second copy (PRD 5.2).
   */
  const deliver = useCallback(
    async (item: Pending) => {
      if (inFlight.current.has(item.clientMessageId)) return
      inFlight.current.add(item.clientMessageId)
      try {
        const stored = await chat.send(conversationId, item.clientMessageId, item.body, item.files.map((f) => f.id))
        syncRef.current?.receive(stored)
        updatePending(item.clientMessageId, () => null)
      } catch (err) {
        if (isTransient(err) && Date.now() - item.since < SEND_GIVE_UP_MS) return // still "sending…"
        // The text stays on screen with a Retry button, so being told to slow down loses nothing.
        updatePending(item.clientMessageId, (p) => ({ ...p, state: 'failed', error: failureText(err) }))
      } finally {
        inFlight.current.delete(item.clientMessageId)
      }
    },
    [conversationId, updatePending],
  )

  const retryPending = useCallback(() => {
    for (const p of pendingRef.current) {
      if (p.state === 'sending') void deliver(p)
    }
  }, [deliver])

  const setTypingFor = useCallback(function update(userId: string, isTyping: boolean) {
    window.clearTimeout(typingTimers.current.get(userId))
    typingTimers.current.delete(userId)
    if (isTyping) {
      typingTimers.current.set(userId, window.setTimeout(() => update(userId, false), TYPING_SHOWN_MS))
    }
    setTyping((now) => {
      if (now.has(userId) === isTyping) return now
      const next = new Set(now)
      if (isTyping) next.add(userId)
      else next.delete(userId)
      return next
    })
  }, [])

  useEffect(() => {
    const timers = typingTimers.current
    return () => timers.forEach((timer) => window.clearTimeout(timer))
  }, [])

  // The parent gives this component key={conversationId}, so switching conversations mounts a fresh
  // one with empty state; nothing needs resetting here.
  useEffect(() => {
    chat.conversation(conversationId).then(setConversation).catch((err: unknown) => {
      setError(err instanceof ApiError ? err.message : 'Could not load this conversation')
    })

    const sync = new ConversationSync(
      {
        latest: () => chat.history(conversationId),
        changesAfter: (after) => chat.changesAfter(conversationId, after),
      },
      (next) => {
        setView(next)
        if (next.loaded) setNeedsJoin(false)
      },
      (err) => {
        if (err instanceof ApiError && err.status === 403) {
          setNeedsJoin(true)
        } else if (err instanceof ApiError && err.status === 404) {
          sync.stop()
          setError('This conversation is no longer available to you')
        }
        // Anything else (offline, a restart) is retried: by the next gap check or reconnect.
      },
    )
    syncRef.current = sync
    // Load now rather than wait for the socket: anything missed before it is ready is fetched when
    // it says "ready".
    void sync.start()
    const unsubscribe = live.subscribe((event) => {
      if (event.kind === 'ready') {
        void sync.resync()
        retryPending()
      } else if (event.frame.type === 'message' && event.frame.data.conversationId === conversationId) {
        sync.receive(event.frame.data)
        setTypingFor(event.frame.data.senderId, false)
      } else if (event.frame.type === 'typing' && event.frame.data.conversationId === conversationId) {
        setTypingFor(event.frame.data.userId, true)
      }
    })
    const timer = window.setInterval(retryPending, SEND_RETRY_EVERY_MS)
    return () => {
      window.clearInterval(timer)
      unsubscribe()
      sync.stop()
    }
  }, [conversationId, live, retryPending, setTypingFor])

  const lastSeq = messages.at(-1)?.seq
  useEffect(() => {
    bottomRef.current?.scrollIntoView({ block: 'end' })
  }, [lastSeq, pending.length])

  // Read means shown on a visible tab: a background tab must not clear the count (PRD 3.7).
  const joined = conversation?.joined === true
  useEffect(() => {
    if (!joined || lastSeq === undefined) return
    let timer: number | undefined
    const markIfVisible = () => {
      if (document.visibilityState !== 'visible') return
      window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        // If this fails, the next message, or coming back to the tab, tries again.
        chat.markRead(conversationId, lastSeq).then((r) => onRead(conversationId, r.lastReadSeq)).catch(() => {})
      }, MARK_READ_DELAY_MS)
    }
    markIfVisible()
    document.addEventListener('visibilitychange', markIfVisible)
    return () => {
      window.clearTimeout(timer)
      document.removeEventListener('visibilitychange', markIfVisible)
    }
  }, [conversationId, joined, lastSeq, onRead])

  async function loadOlder() {
    const first = messages[0]
    if (!first) return
    syncRef.current?.addOlder(await chat.history(conversationId, first.seq))
  }

  function onSend(event: FormEvent) {
    event.preventDefault()
    const body = draft.trim()
    if (!uploadsReady || (!body && uploads.length === 0)) return
    const files = uploads.flatMap((u) => (u.stored ? [u.stored] : []))
    const item: Pending = { clientMessageId: crypto.randomUUID(), body, files, since: Date.now(), state: 'sending' }
    setPending((list) => [...list, item])
    setDraft('')
    setUploads([])
    void deliver(item)
  }

  function chooseFiles(chosen: File[]) {
    setError(null)
    if (uploads.length + chosen.length > MAX_FILES) {
      setError(`A message can have at most ${MAX_FILES} files`)
      return
    }
    for (const file of chosen) {
      const upload: Upload = { key: crypto.randomUUID(), name: file.name, size: file.size, error: refusal(file) ?? undefined }
      setUploads((list) => [...list, upload])
      if (upload.error) continue
      const update = (change: Partial<Upload>) =>
        setUploads((list) => list.map((u) => (u.key === upload.key ? { ...u, ...change } : u)))
      chat.upload(conversationId, file).then(
        (stored) => update({ stored }),
        (err: unknown) => update({ error: uploadFailureText(err) }),
      )
    }
  }

  /** The user decides to try again after a failure: another minute of automatic retries. */
  function retryNow(item: Pending) {
    const restarted: Pending = { ...item, since: Date.now(), state: 'sending', error: undefined }
    updatePending(item.clientMessageId, () => restarted)
    void deliver(restarted)
  }

  async function saveEdit() {
    if (!editing) return
    try {
      syncRef.current?.receive(await chat.edit(conversationId, editing.id, editing.body))
      setEditing(null)
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not save the edit')
    }
  }

  async function deleteMessage(message: Message) {
    if (!window.confirm('Delete this message?')) return
    try {
      await chat.remove(conversationId, message.id)
      // The delete returns no body. Its live event will come, but fetch it now in case it doesn't.
      await syncRef.current?.resync()
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not delete the message')
    }
  }

  async function act(action: () => Promise<unknown>) {
    setError(null)
    try {
      await action()
      setConversation(await chat.conversation(conversationId))
      onChanged()
      await syncRef.current?.start()
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Something went wrong')
    }
  }

  if (!conversation) {
    return <div className="p-6 text-slate-500">{error ?? 'Loading…'}</div>
  }

  // One still uploading or refused must be waited for or taken out: a message never leaves without a
  // file its writer still sees attached.
  const uploadsReady = uploads.every((u) => u.stored)
  const isChannel = conversation.kind === 'CHANNEL'
  const readOnly = conversation.archived

  return (
    <section className="flex h-full min-h-0 flex-col">
      <div className="flex items-center justify-between border-b border-slate-200 bg-white px-4 py-2">
        <div>
          <h2 className="font-semibold">
            {conversationLabel(conversation)}
            {conversation.privateChannel && <span className="ml-2 text-xs text-slate-500">private</span>}
            {readOnly && <span className="ml-2 text-xs text-amber-700">archived</span>}
          </h2>
        </div>
        <div className="flex items-center gap-2 text-sm">
          {isChannel && conversation.joined && !readOnly && (
            <AddPeople conversationId={conversationId} members={members} onAdded={() => void act(async () => {})} />
          )}
          {isChannel && conversation.joined && !conversation.defaultChannel && (
            <button className="rounded border border-slate-300 px-2 py-1" onClick={() => void act(() => chat.leave(conversationId))}>
              Leave
            </button>
          )}
          {isChannel && isOwner && !readOnly && !conversation.defaultChannel && (
            <button
              className="rounded border border-slate-300 px-2 py-1"
              onClick={() => window.confirm('Archive this channel? It becomes read-only.') && void act(() => chat.archive(conversationId))}
            >
              Archive
            </button>
          )}
        </div>
      </div>

      {error && <p className="bg-red-50 px-4 py-2 text-sm text-red-700">{error}</p>}

      <div className="min-h-0 flex-1 overflow-y-auto px-4 py-3">
        {needsJoin ? (
          <div className="mt-10 text-center">
            <p className="text-slate-600">Join {conversationLabel(conversation)} to read and post.</p>
            <button className="mt-3 rounded bg-slate-900 px-4 py-2 text-white" onClick={() => void act(() => chat.join(conversationId))}>
              Join channel
            </button>
          </div>
        ) : (
          <>
            {view.hasMore && (
              <button className="mb-3 text-sm text-blue-700" onClick={() => void loadOlder()}>
                Load older messages
              </button>
            )}
            {messages.length === 0 && pending.length === 0 && <p className="text-sm text-slate-500">No messages yet.</p>}
            <ul className="space-y-2">
              {messages.map((m) => {
                const mine = m.senderId === user?.id
                return (
                  <li key={m.seq} className="group">
                    <div className="flex items-baseline gap-2">
                      <span className="text-sm font-semibold">{names.get(m.senderId) ?? 'Former member'}</span>
                      <span className="text-xs text-slate-400">{new Date(m.createdAt).toLocaleTimeString()}</span>
                      {mine && !m.deleted && !readOnly && editing?.id !== m.id && (
                        <span className="hidden gap-2 text-xs text-slate-500 group-hover:flex">
                          <button onClick={() => setEditing({ id: m.id, body: m.body ?? '' })}>Edit</button>
                          <button onClick={() => void deleteMessage(m)}>Delete</button>
                        </span>
                      )}
                    </div>
                    {editing?.id === m.id ? (
                      <div className="mt-1 flex gap-2">
                        <input
                          className="flex-1 rounded border border-slate-300 px-2 py-1 text-sm"
                          value={editing.body}
                          maxLength={4000}
                          onChange={(e) => setEditing({ id: m.id, body: e.target.value })}
                          onKeyDown={(e) => e.key === 'Enter' && void saveEdit()}
                        />
                        <button className="text-sm text-blue-700" onClick={() => void saveEdit()}>Save</button>
                        <button className="text-sm text-slate-500" onClick={() => setEditing(null)}>Cancel</button>
                      </div>
                    ) : m.deleted ? (
                      <p className="text-sm italic text-slate-400">message deleted</p>
                    ) : (
                      // Rendered as text: React escapes it, so a message can never run script (PRD 3.5).
                      <p className="whitespace-pre-wrap break-words text-sm">
                        {m.body}
                        {m.editedAt && <span className="ml-1 text-xs text-slate-400">(edited)</span>}
                      </p>
                    )}
                    <Attachments files={m.attachments ?? []} />
                  </li>
                )
              })}
              {pending.map((p) => (
                <li key={p.clientMessageId} className="opacity-70">
                  <span className="text-sm font-semibold">{user?.displayName}</span>
                  <p className="whitespace-pre-wrap break-words text-sm">{p.body}</p>
                  <Attachments files={p.files} />
                  {p.state === 'failed' ? (
                    <p className="text-xs text-red-700">
                      {p.error}{' '}
                      <button className="underline" onClick={() => retryNow(p)}>Retry</button>{' '}
                      <button
                        className="underline"
                        onClick={() => setPending((list) => list.filter((x) => x.clientMessageId !== p.clientMessageId))}
                      >
                        Discard
                      </button>
                    </p>
                  ) : (
                    <p className="text-xs text-slate-400">Sending…</p>
                  )}
                </li>
              ))}
            </ul>
            <div ref={bottomRef} />
          </>
        )}
      </div>

      <p className="h-5 px-4 text-xs text-slate-500" aria-live="polite">{typingText([...typing].map((id) => names.get(id) ?? 'Someone'))}</p>

      {!needsJoin && !readOnly && (
        <form onSubmit={onSend} className="flex flex-wrap gap-2 border-t border-slate-200 bg-white p-3">
          {uploads.length > 0 && (
            <ul className="flex w-full flex-wrap gap-2">
              {uploads.map((u) => (
                <li key={u.key} className={`flex items-center gap-2 rounded border px-2 py-1 text-xs ${u.error ? 'border-red-300 text-red-700' : 'border-slate-300'}`}>
                  <span className="max-w-40 truncate">{u.name}</span>
                  <span>{u.error ?? (u.stored ? fileSize(u.size) : 'uploading…')}</span>
                  <button type="button" aria-label={`Remove ${u.name}`} onClick={() => setUploads((list) => list.filter((x) => x.key !== u.key))}>✕</button>
                </li>
              ))}
            </ul>
          )}
          <input
            ref={fileInput}
            type="file"
            multiple
            hidden
            accept={ACCEPTED_TYPES.join(',')}
            onChange={(e) => {
              chooseFiles([...(e.target.files ?? [])])
              e.target.value = '' // so that choosing the same file again is noticed
            }}
          />
          <button type="button" className="rounded border border-slate-300 px-3 py-2" aria-label="Attach files" onClick={() => fileInput.current?.click()}>
            Attach
          </button>
          <input
            className="flex-1 rounded border border-slate-300 px-3 py-2"
            placeholder={`Message ${conversationLabel(conversation)}`}
            value={draft}
            maxLength={4000}
            onChange={(e) => {
              setDraft(e.target.value)
              if (e.target.value.trim()) live.typing(conversationId)
            }}
          />
          <button className="rounded bg-slate-900 px-4 py-2 text-white" disabled={!uploadsReady || (!draft.trim() && uploads.length === 0)}>Send</button>
        </form>
      )}
    </section>
  )
}

function typingText(names: string[]): string {
  if (names.length === 0) return ''
  if (names.length === 1) return `${names[0]} is typing…`
  if (names.length === 2) return `${names[0]} and ${names[1]} are typing…`
  return 'Several people are typing…'
}

function AddPeople({ conversationId, members, onAdded }: { conversationId: string; members: Member[]; onAdded: () => void }) {
  const [open, setOpen] = useState(false)
  const [inside, setInside] = useState<Set<string>>(new Set())
  const [error, setError] = useState<string | null>(null)

  async function show() {
    setOpen(true)
    const current = await chat.conversationMembers(conversationId)
    setInside(new Set(current.map((u) => u.id)))
  }

  async function add(userId: string) {
    try {
      await chat.addToConversation(conversationId, userId)
      setInside((s) => new Set(s).add(userId))
      onAdded()
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not add them')
    }
  }

  if (!open) {
    return <button className="rounded border border-slate-300 px-2 py-1" onClick={() => void show()}>Add people</button>
  }
  const candidates = members.filter((m) => !inside.has(m.userId))
  return (
    <div className="relative">
      <div className="absolute right-0 top-0 z-10 w-56 rounded border border-slate-200 bg-white p-2 shadow">
        {error && <p className="text-xs text-red-700">{error}</p>}
        {candidates.length === 0 && <p className="text-xs text-slate-500">Everyone is already here.</p>}
        {candidates.map((m) => (
          <button key={m.userId} className="block w-full rounded px-2 py-1 text-left hover:bg-slate-100" onClick={() => void add(m.userId)}>
            {m.displayName}
          </button>
        ))}
        <button className="mt-1 text-xs text-slate-500" onClick={() => setOpen(false)}>Close</button>
      </div>
    </div>
  )
}
