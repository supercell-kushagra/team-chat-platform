import { useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router'
import { ApiError } from '../api/client'
import { chat, conversationLabel, type Conversation, type Member, type Message } from '../api/chat'
import { Attachments } from './Attachments'
import { MessageText } from './MessageText'

type Props = { workspaceId: string; conversations: Conversation[]; members: Member[] }

/** Searches every conversation of the workspace the user can read (PRD 3.9). */
export function SearchPanel({ workspaceId, conversations, members }: Props) {
  const [words, setWords] = useState('')
  /** What the results on screen belong to; the box may have changed since. */
  const [searched, setSearched] = useState<string | null>(null)
  const [results, setResults] = useState<Message[]>([])
  const [next, setNext] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const latest = useRef(0)

  const names = new Map(members.map((m) => [m.userId, m.displayName]))
  const labels = new Map(conversations.map((c) => [c.id, conversationLabel(c)]))

  async function load(query: string, before: string | null) {
    const request = ++latest.current
    setBusy(true)
    setError(null)
    try {
      const page = await chat.search(workspaceId, query, before)
      if (request !== latest.current) return // a newer search has started
      setResults((shown) => (before === null ? page.messages : [...shown, ...page.messages]))
      setNext(page.next)
      setSearched(query)
    } catch (err) {
      if (request !== latest.current) return
      setError(
        !(err instanceof ApiError) ? 'Could not search: check your connection'
        : err.status === 429 ? `Slow down: try again in ${err.retryAfter ?? 'a few'} s`
        : err.message,
      )
    } finally {
      if (request === latest.current) setBusy(false)
    }
  }

  function onSubmit(event: FormEvent) {
    event.preventDefault()
    const query = words.trim()
    if (query) void load(query, null)
  }

  return (
    <div className="flex h-full max-w-3xl flex-col p-4 md:p-6">
      <h2 className="mb-3 text-lg font-semibold">Search messages</h2>
      <form onSubmit={onSubmit} className="flex gap-2">
        <input
          className="min-w-0 flex-1 rounded border border-slate-300 px-3 py-2"
          placeholder={'Words, or "an exact phrase"'}
          aria-label="Search messages"
          value={words}
          maxLength={200}
          autoFocus
          onChange={(e) => setWords(e.target.value)}
        />
        <button className="rounded bg-slate-900 px-4 py-2 text-white" disabled={!words.trim() || busy}>Search</button>
      </form>
      {error && <p className="mt-3 text-sm text-red-700">{error}</p>}
      <div className="mt-4 min-h-0 flex-1 overflow-y-auto">
        {searched !== null && results.length === 0 && (
          <p className="text-sm text-slate-500">No messages contain “{searched}”. Search matches whole words.</p>
        )}
        <ul className="space-y-2">
          {results.map((m) => (
            <li key={m.id} className="rounded border border-slate-200 bg-white px-4 py-2">
              <div className="flex items-baseline gap-2 text-xs text-slate-500">
                <Link className="font-semibold text-blue-700" to={`/w/${workspaceId}/c/${m.conversationId}`}>
                  {labels.get(m.conversationId) ?? 'Conversation'}
                </Link>
                <span>{names.get(m.senderId) ?? 'Former member'}</span>
                <span>{new Date(m.createdAt).toLocaleString()}</span>
              </div>
              <p className="whitespace-pre-wrap break-words text-sm"><MessageText text={m.body} /></p>
              <Attachments files={m.attachments ?? []} />
            </li>
          ))}
        </ul>
        {next !== null && searched !== null && (
          <button className="mt-3 text-sm text-blue-700" disabled={busy} onClick={() => void load(searched, next)}>
            Show more
          </button>
        )}
      </div>
    </div>
  )
}
