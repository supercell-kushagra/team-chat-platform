import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router'
import { ApiError } from '../api/client'
import { chat, type Conversation, type Invite, type Member } from '../api/chat'

function errorText(err: unknown, fallback: string) {
  return err instanceof ApiError ? err.message : fallback
}

export function ChannelsPanel({ workspaceId, isOwner, onChanged }: { workspaceId: string; isOwner: boolean; onChanged: () => Promise<void> }) {
  const navigate = useNavigate()
  const [channels, setChannels] = useState<Conversation[]>([])
  const [name, setName] = useState('')
  const [isPrivate, setIsPrivate] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(() => chat.channels(workspaceId).then(setChannels), [workspaceId])
  useEffect(() => {
    void load()
  }, [load])

  async function create(event: FormEvent) {
    event.preventDefault()
    setError(null)
    try {
      const created = await chat.createChannel(workspaceId, name, isPrivate)
      await onChanged()
      navigate(`/w/${workspaceId}/c/${created.id}`)
    } catch (err) {
      setError(errorText(err, 'Could not create the channel'))
    }
  }

  async function join(id: string) {
    await chat.join(id)
    await onChanged()
    navigate(`/w/${workspaceId}/c/${id}`)
  }

  return (
    <div className="max-w-xl p-4 md:p-6">
      <h2 className="mb-3 text-lg font-semibold">Channels</h2>
      <ul className="divide-y divide-slate-200 rounded border border-slate-200 bg-white">
        {channels.map((c) => (
          <li key={c.id} className="flex items-center justify-between gap-4 px-4 py-2">
            <span className="min-w-0 break-words">
              #{c.name}
              {c.privateChannel && <span className="ml-2 text-xs text-slate-500">private</span>}
              {c.archived && <span className="ml-2 text-xs text-amber-700">archived</span>}
              <span className="ml-2 text-xs text-slate-400">{c.memberCount} members</span>
            </span>
            {c.joined ? (
              <button className="text-sm text-blue-700" onClick={() => navigate(`/w/${workspaceId}/c/${c.id}`)}>Open</button>
            ) : (
              <button className="text-sm text-blue-700" onClick={() => void join(c.id)}>Join</button>
            )}
          </li>
        ))}
      </ul>
      {isOwner && (
        <form onSubmit={create} className="mt-6 rounded border border-slate-200 bg-white p-4">
          <h3 className="mb-2 font-semibold">New channel</h3>
          <div className="flex gap-2">
            <input
              className="min-w-0 flex-1 rounded border border-slate-300 px-3 py-2"
              placeholder="e.g. design-reviews"
              value={name}
              maxLength={41}
              required
              onChange={(e) => setName(e.target.value)}
            />
            <button className="rounded bg-slate-900 px-4 py-2 text-white">Create</button>
          </div>
          <label className="mt-2 flex items-center gap-2 text-sm">
            <input type="checkbox" checked={isPrivate} onChange={(e) => setIsPrivate(e.target.checked)} />
            Private: only people added to it can see it
          </label>
          {error && <p className="mt-2 text-sm text-red-700">{error}</p>}
        </form>
      )}
    </div>
  )
}

type MembersProps = {
  workspaceId: string
  members: Member[]
  online: ReadonlySet<string>
  currentUserId: string
  isOwner: boolean
  onOpenDm: (userId: string) => void
  onChanged: () => Promise<void>
}

/** Not by colour alone: the state is also in the label. */
export function OnlineDot({ online }: { online: boolean }) {
  const label = online ? 'online' : 'offline'
  return (
    <span
      role="img"
      aria-label={label}
      title={label}
      className={`mr-2 inline-block h-2 w-2 rounded-full border ${online ? 'border-emerald-500 bg-emerald-500' : 'border-slate-400'}`}
    />
  )
}

export function MembersPanel({ workspaceId, members, online, currentUserId, isOwner, onOpenDm, onChanged }: MembersProps) {
  const [error, setError] = useState<string | null>(null)

  async function remove(member: Member) {
    if (!window.confirm(`Remove ${member.displayName} from this workspace? They lose access at once.`)) return
    try {
      await chat.removeMember(workspaceId, member.userId)
      await onChanged()
    } catch (err) {
      setError(errorText(err, 'Could not remove them'))
    }
  }

  return (
    <div className="max-w-xl p-4 md:p-6">
      <h2 className="mb-3 text-lg font-semibold">Members</h2>
      {error && <p className="mb-2 text-sm text-red-700">{error}</p>}
      <ul className="divide-y divide-slate-200 rounded border border-slate-200 bg-white">
        {members.map((m) => (
          <li key={m.userId} className="flex items-center justify-between gap-4 px-4 py-2">
            <span className="min-w-0 break-words">
              <OnlineDot online={online.has(m.userId)} />
              {m.displayName}
              {m.userId === currentUserId && <span className="ml-1 text-slate-500">(you)</span>}
              {m.role === 'OWNER' && <span className="ml-2 text-xs text-slate-500">owner</span>}
            </span>
            {m.userId !== currentUserId && (
              <span className="flex shrink-0 gap-3 text-sm">
                <button className="text-blue-700" onClick={() => onOpenDm(m.userId)}>Message</button>
                {isOwner && <button className="text-red-700" onClick={() => void remove(m)}>Remove</button>}
              </span>
            )}
          </li>
        ))}
      </ul>
    </div>
  )
}

export function InvitesPanel({ workspaceId }: { workspaceId: string }) {
  const [invites, setInvites] = useState<Invite[]>([])
  const [newLink, setNewLink] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(() => chat.invites(workspaceId).then(setInvites), [workspaceId])
  useEffect(() => {
    void load()
  }, [load])

  async function create() {
    setError(null)
    try {
      const invite = await chat.createInvite(workspaceId)
      setNewLink(`${window.location.origin}/join#${invite.token}`)
      await load()
    } catch (err) {
      setError(errorText(err, 'Could not create a link'))
    }
  }

  async function revoke(id: string) {
    await chat.revokeInvite(workspaceId, id)
    await load()
  }

  return (
    <div className="max-w-xl p-4 md:p-6">
      <h2 className="mb-1 text-lg font-semibold">Invite people</h2>
      <p className="mb-3 text-sm text-slate-600">An invite link works for 7 days, for anyone who has it, until you revoke it.</p>
      <button className="rounded bg-slate-900 px-4 py-2 text-white" onClick={() => void create()}>Create invite link</button>
      {error && <p className="mt-2 text-sm text-red-700">{error}</p>}
      {newLink && (
        <div className="mt-3 rounded border border-green-200 bg-green-50 p-3 text-sm">
          <p className="mb-1">Copy this link now. It is shown only once.</p>
          <div className="flex gap-2">
            <input readOnly className="min-w-0 flex-1 rounded border border-slate-300 px-2 py-1 font-mono text-xs" value={newLink} />
            <button className="text-blue-700" onClick={() => void navigator.clipboard.writeText(newLink)}>Copy</button>
          </div>
        </div>
      )}
      <h3 className="mb-2 mt-6 font-semibold">Active links</h3>
      {invites.length === 0 ? (
        <p className="text-sm text-slate-500">None.</p>
      ) : (
        <ul className="divide-y divide-slate-200 rounded border border-slate-200 bg-white text-sm">
          {invites.map((i) => (
            <li key={i.id} className="flex items-center justify-between gap-4 px-4 py-2">
              <span>Created {new Date(i.createdAt).toLocaleString()} · expires {new Date(i.expiresAt).toLocaleDateString()}</span>
              <button className="text-red-700" onClick={() => void revoke(i.id)}>Revoke</button>
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}
