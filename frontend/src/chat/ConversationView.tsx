import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router'
import { ApiError, isTransient } from '../api/client'
import { chat, conversationLabel, type Attachment, type Conversation, type Member, type Message } from '../api/chat'
import { useAuth } from '../auth/AuthContext'
import type { LiveSocket } from '../realtime/liveSocket'
import { Attachments } from './Attachments'
import { ConversationSync, FETCH_AGAIN_MS, type SyncView } from './conversationSync'
import { ACCEPTED_TYPES, fileSize, MAX_FILES, refusal } from './files'
import { MessageText } from './MessageText'
import type { Outbox, Pending } from './outbox'

/** A file chosen for the message being written. It is uploaded at once; stored is set when that worked. */
type Upload = { key: string; name: string; size: number; stored?: Attachment; error?: string }

/** "Is typing" disappears this long after the last sign of it (PRD 3.6). */
const TYPING_SHOWN_MS = 5000

/** Messages arriving in a burst are marked read together. */
const MARK_READ_DELAY_MS = 300

function uploadFailureText(err: unknown): string {
  // A proxy's own answers have no text worth showing.
  if (!(err instanceof ApiError) || (isTransient(err) && !err.problem)) return 'not uploaded: check your connection'
  if (err.status === 429) return `slow down: try again in ${err.retryAfter ?? 'a few'} s`
  return err.message
}

/** If this fails, the server removes the file after an hour. If it was sent after all, it stays. */
function discardUpload(file: Attachment) {
  chat.discardUpload(file.id).catch(() => {})
}

type Props = {
  conversationId: string
  live: LiveSocket
  /** The messages on their way. Owned by the page, so that they are still sent after leaving this conversation. */
  outbox: Outbox
  members: Member[]
  isOwner: boolean
  canAttach: boolean
  /** Something lies over it, so that nobody sees what arrives. */
  covered: boolean
  onChanged: () => void
  onRead: (conversationId: string, seq: number) => void
}

export function ConversationView({ conversationId, live, outbox, members, isOwner, canAttach, covered, onChanged, onRead }: Props) {
  const { user } = useAuth()
  const navigate = useNavigate()
  const [conversation, setConversation] = useState<Conversation | null>(null)
  const [view, setView] = useState<SyncView>({ messages: [], hasMore: false, loaded: false })
  const [pending, setPending] = useState<readonly Pending[]>([])
  const [draft, setDraft] = useState('')
  const [uploads, setUploads] = useState<Upload[]>([])
  /** The files of the message being written, by key: null while still uploading. */
  const attached = useRef(new Map<string, Attachment | null>())
  const fileInput = useRef<HTMLInputElement>(null)
  const [error, setError] = useState<string | null>(null)
  const [needsJoin, setNeedsJoin] = useState(false)
  const [editing, setEditing] = useState<{ id: string; body: string; error?: string } | null>(null)
  const bottomRef = useRef<HTMLDivElement>(null)
  const syncRef = useRef<ConversationSync | null>(null)

  const [typing, setTyping] = useState<ReadonlySet<string>>(new Set())
  const typingTimers = useRef(new Map<string, number>())

  const names = new Map(members.map((m) => [m.userId, m.displayName]))
  const messages = view.messages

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

  // Leaving the conversation drops the message being written, and its files with it.
  useEffect(() => {
    const files = attached.current
    return () => {
      files.forEach((stored) => stored && discardUpload(stored))
      files.clear()
    }
  }, [])

  // The conversation itself: its name, and whether it is archived or joined. Opened while offline, it
  // shows "Loading…" until this gets an answer.
  useEffect(() => {
    let again: number | undefined
    let left = false
    function load() {
      chat.conversation(conversationId).then(setConversation, (err: unknown) => {
        if (left) return
        if (isTransient(err)) again = window.setTimeout(load, FETCH_AGAIN_MS)
        else setError((err as ApiError).message)
      })
    }
    load()
    return () => {
      left = true
      window.clearTimeout(again)
    }
  }, [conversationId])

  // Its messages. The parent gives this component key={conversationId}, so switching conversations
  // mounts a fresh one with empty state; nothing needs resetting here.
  useEffect(() => {
    const sync = new ConversationSync(
      {
        latest: () => chat.history(conversationId),
        changesAfter: (after) => chat.changesAfter(conversationId, after),
        before: (seq) => chat.history(conversationId, seq),
      },
      (next) => {
        setView(next)
        outbox.confirm(next.messages)
        if (next.loaded) setNeedsJoin(false)
      },
      (err) => {
        if (err instanceof ApiError && err.status === 403) {
          setNeedsJoin(true)
        } else if (err instanceof ApiError && err.status === 404) {
          sync.stop()
          setError('This conversation is no longer available to you')
        }
        // No answer (offline, a restart): it tries again by itself.
      },
    )
    syncRef.current = sync
    const detach = outbox.attach({ onPending: setPending, onStored: (message) => sync.receive(message) })
    // Load now rather than wait for the socket: anything missed before it is ready is fetched when
    // it says "ready".
    void sync.start()
    const unsubscribe = live.subscribe((event) => {
      if (event.kind === 'ready') {
        void sync.resync()
      } else if (event.frame.type === 'message' && event.frame.data.conversationId === conversationId) {
        sync.receive(event.frame.data)
        setTypingFor(event.frame.data.senderId, false)
      } else if (event.frame.type === 'typing' && event.frame.data.conversationId === conversationId) {
        setTypingFor(event.frame.data.userId, true)
      }
    })
    return () => {
      unsubscribe()
      detach()
      sync.stop()
    }
  }, [conversationId, live, outbox, setTypingFor])

  const lastSeq = messages.at(-1)?.seq
  useEffect(() => {
    bottomRef.current?.scrollIntoView({ block: 'end' })
  }, [lastSeq, pending.length])

  // Read means shown: a background tab, or a covered chat, must not clear the count (PRD 3.7).
  const joined = conversation?.joined === true
  useEffect(() => {
    if (!joined || covered || lastSeq === undefined) return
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
  }, [conversationId, joined, covered, lastSeq, onRead])

  async function loadOlder() {
    setError(null)
    try {
      await syncRef.current?.loadOlder()
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not load older messages: check your connection')
    }
  }

  function onSend(event: FormEvent) {
    event.preventDefault()
    const body = draft.trim()
    if (!uploadsReady || (!body && uploads.length === 0)) return
    outbox.add(body, uploads.flatMap((u) => (u.stored ? [u.stored] : [])))
    attached.current.clear() // they are that message's now
    setDraft('')
    setUploads([])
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
      attached.current.set(upload.key, null)
      const update = (change: Partial<Upload>) =>
        setUploads((list) => list.map((u) => (u.key === upload.key ? { ...u, ...change } : u)))
      chat.upload(conversationId, file).then(
        (stored) => {
          if (!attached.current.has(upload.key)) return discardUpload(stored) // taken out meanwhile
          attached.current.set(upload.key, stored)
          update({ stored })
        },
        (err: unknown) => update({ error: uploadFailureText(err) }),
      )
    }
  }

  /** Takes a file out of the message. An upload nobody sends would take up the workspace's space for an hour. */
  function takeOut({ key, stored }: Upload) {
    attached.current.delete(key)
    setUploads((list) => list.filter((u) => u.key !== key))
    if (stored) discardUpload(stored)
  }

  function discard(item: Pending) {
    outbox.discard(item.clientMessageId)
    item.files.forEach(discardUpload)
  }

  async function saveEdit() {
    if (!editing) return
    try {
      syncRef.current?.receive(await chat.edit(conversationId, editing.id, editing.body))
      setEditing(null)
    } catch (err) {
      // Kept with the edit, so that it goes away with it.
      const error = err instanceof ApiError ? err.message : 'Could not save the edit'
      setEditing((now) => now && { ...now, error })
    }
  }

  async function deleteMessage(message: Message) {
    if (!window.confirm('Delete this message?')) return
    setError(null)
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
      onChanged()
      setConversation(await chat.conversation(conversationId))
      await syncRef.current?.start()
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Something went wrong')
    }
  }

  async function leave({ privateChannel, workspaceId }: Conversation) {
    if (!privateChannel) return act(() => chat.leave(conversationId))
    // From outside, a private channel is "not found": there is nothing left to show here.
    setError(null)
    try {
      await chat.leave(conversationId)
      onChanged()
      navigate(`/w/${workspaceId}`)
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
      <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-1 border-b border-slate-200 bg-white px-4 py-2">
        <div className="min-w-0">
          <h2 className="break-words font-semibold">
            {conversationLabel(conversation)}
            {conversation.privateChannel && <span className="ml-2 text-xs text-slate-500">private</span>}
            {readOnly && <span className="ml-2 text-xs text-amber-700">archived</span>}
          </h2>
        </div>
        <div className="ml-auto flex items-center gap-2 text-sm">
          {isChannel && conversation.joined && !readOnly && (
            <AddPeople conversationId={conversationId} members={members} onAdded={() => void act(async () => {})} />
          )}
          {isChannel && conversation.joined && !conversation.defaultChannel && (
            <button className="rounded border border-slate-300 px-2 py-1" onClick={() => void leave(conversation)}>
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
            {messages.length === 0 && pending.length === 0 && (
              <p className="text-sm text-slate-500">{view.loaded ? 'No messages yet.' : 'Loading…'}</p>
            )}
            <ul className="space-y-2">
              {messages.map((m) => {
                const mine = m.senderId === user?.id
                // The server decides for itself; this only hides buttons that would be refused.
                const canEdit = mine && !readOnly
                const canDelete = mine || (isOwner && isChannel)
                return (
                  <li key={m.seq} className="group">
                    <div className="flex items-baseline gap-2">
                      <span className="text-sm font-semibold">{names.get(m.senderId) ?? 'Former member'}</span>
                      <span className="text-xs text-slate-400">{new Date(m.createdAt).toLocaleTimeString()}</span>
                      {(canEdit || canDelete) && !m.deleted && editing?.id !== m.id && (
                        <span className="hidden gap-2 text-xs text-slate-500 group-hover:flex touch:flex touch:gap-4">
                          {canEdit && <button onClick={() => setEditing({ id: m.id, body: m.body ?? '' })}>Edit</button>}
                          {canDelete && <button onClick={() => void deleteMessage(m)}>Delete</button>}
                        </span>
                      )}
                    </div>
                    {editing?.id === m.id ? (
                      <div className="mt-1 flex flex-wrap gap-2">
                        <input
                          // 16 px on a touch screen: iPhones zoom the page in on anything smaller.
                          className="min-w-0 flex-1 rounded border border-slate-300 px-2 py-1 text-sm touch:text-base"
                          aria-label="Edit message"
                          value={editing.body}
                          maxLength={4000}
                          onChange={(e) => setEditing({ id: m.id, body: e.target.value })}
                          onKeyDown={(e) => e.key === 'Enter' && void saveEdit()}
                        />
                        <button className="text-sm text-blue-700" onClick={() => void saveEdit()}>Save</button>
                        <button className="text-sm text-slate-500" onClick={() => setEditing(null)}>Cancel</button>
                        {editing.error && <p className="w-full text-xs text-red-700">{editing.error}</p>}
                      </div>
                    ) : m.deleted ? (
                      <p className="text-sm italic text-slate-400">message deleted</p>
                    ) : (
                      <p className="whitespace-pre-wrap break-words text-sm">
                        <MessageText text={m.body} />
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
                  <p className="whitespace-pre-wrap break-words text-sm"><MessageText text={p.body} /></p>
                  <Attachments files={p.files} />
                  {p.state === 'failed' ? (
                    <p className="text-xs text-red-700">
                      {p.error}{' '}
                      <button className="underline" onClick={() => outbox.retry(p.clientMessageId)}>Retry</button>{' '}
                      <button className="underline" onClick={() => discard(p)}>Discard</button>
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
                  <button type="button" aria-label={`Remove ${u.name}`} onClick={() => takeOut(u)}>✕</button>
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
          {canAttach && (
            <button type="button" className="rounded border border-slate-300 px-3 py-2" aria-label="Attach files" onClick={() => fileInput.current?.click()}>
              Attach
            </button>
          )}
          <input
            className="min-w-0 flex-1 rounded border border-slate-300 px-3 py-2"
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
