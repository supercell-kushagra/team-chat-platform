import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, Navigate, useNavigate, useParams } from 'react-router'
import { ApiError } from '../api/client'
import { chat, conversationLabel, type Conversation, type Member, type Workspace } from '../api/chat'
import { useAuth } from '../auth/AuthContext'
import { ConversationView } from '../chat/ConversationView'
import { DemoBanner } from '../chat/DemoBanner'
import { Outboxes } from '../chat/outbox'
import { SearchPanel } from '../chat/SearchPanel'
import { UnreadTracker } from '../chat/unreadTracker'
import { ChannelsPanel, InvitesPanel, MembersPanel, OnlineDot } from '../chat/WorkspacePanels'
import { LiveSocket, type LiveStatus } from '../realtime/liveSocket'
import type { DemoPageState } from './DemoPage'

export function WorkspacePage() {
  const { workspaceId = '', conversationId, panel } = useParams()
  const { user, refresh: refreshUser } = useAuth()
  const navigate = useNavigate()
  const [workspace, setWorkspace] = useState<Workspace | null>(null)
  const [sidebar, setSidebar] = useState<Conversation[]>([])
  const [members, setMembers] = useState<Member[]>([])
  const [missing, setMissing] = useState(false)
  const [removed, setRemoved] = useState(false)
  const [liveStatus, setLiveStatus] = useState<LiveStatus>('connecting')
  const [unread, setUnread] = useState<Map<string, number>>(new Map())
  const [online, setOnline] = useState<ReadonlySet<string>>(new Set())
  const sidebarIds = useRef(new Set<string>())
  const memberIds = useRef(new Set<string>())
  /** Presence changes heard since the online list was last requested. */
  const presenceSince = useRef(new Map<string, boolean>())
  const userId = user?.id ?? ''
  const inDemo = user?.demo === true
  const tracker = useMemo(() => new UnreadTracker(userId, setUnread), [userId])

  const refresh = useCallback(
    () =>
      Promise.all([chat.workspace(workspaceId), chat.sidebar(workspaceId), chat.members(workspaceId)])
        .then(([w, s, m]) => {
          setWorkspace(w)
          setSidebar(s)
          tracker.load(s)
          setMembers(m)
        })
        .catch((err: unknown) => {
          if (err instanceof ApiError && err.status === 404) setMissing(true)
        }),
    [workspaceId, tracker],
  )

  const loadPresence = useCallback(() => {
    const since = new Map<string, boolean>()
    presenceSince.current = since
    // Changes that arrive while the list is on its way are newer than the list.
    chat.presence(workspaceId).then(({ online: ids }) => {
      const now = new Set(ids)
      since.forEach((isOnline, id) => (isOnline ? now.add(id) : now.delete(id)))
      setOnline(now)
    }, () => {})
  }, [workspaceId])

  useEffect(() => {
    refresh()
  }, [refresh])

  useEffect(() => {
    tracker.start(() => void refresh())
    return () => tracker.stop()
  }, [tracker, refresh])

  useEffect(() => {
    memberIds.current = new Set(members.map((m) => m.userId))
  }, [members])

  // Kept by the page, not by the open conversation: switching to another one must not lose a message
  // that is still being sent (PRD 5.7).
  const outboxes = useMemo(
    () => new Outboxes((id, item) => chat.send(id, item.clientMessageId, item.body, item.files.map((f) => f.id))),
    // New ones for another workspace or user: nobody may send what somebody else wrote.
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [workspaceId, userId],
  )

  useEffect(() => () => outboxes.clear(), [outboxes])

  const onRead = useCallback((id: string, seq: number) => tracker.read(id, seq), [tracker])

  useEffect(() => {
    sidebarIds.current = new Set(sidebar.map((c) => c.id))
  }, [sidebar])

  // One live connection per tab, for this workspace (ARCHITECTURE §6). Created here, connected in
  // the effect below.
  const live = useMemo(
    () =>
      new LiveSocket(workspaceId, {
        checkAccess: () =>
          chat.workspace(workspaceId).then(
            () => 'retry' as const,
            (err: unknown) => (err instanceof ApiError && (err.status === 401 || err.status === 404) ? 'stop' : 'retry'),
          ),
        onStatus: setLiveStatus,
        // A demo ends together with its sign-in, but its visitor has no use for the sign-in page.
        onStopped: (reason) => (reason === 'signed-out' && !inDemo ? void refreshUser() : setRemoved(true)),
      }),
    [workspaceId, inDemo, refreshUser],
  )

  useEffect(() => {
    const socket = live
    const unsubscribe = socket.subscribe((event) => {
      if (event.kind === 'ready') {
        // Back after a disconnect: the sidebar may have missed new DMs or channels.
        void refresh()
        loadPresence()
        outboxes.resume()
      } else if (event.frame.type === 'workspace.removed') {
        socket.close()
        setRemoved(true)
      } else if (event.frame.type === 'message') {
        tracker.message(event.frame.data)
        // A conversation we don't show yet, e.g. someone's first DM to us.
        if (!sidebarIds.current.has(event.frame.data.conversationId)) void refresh()
      } else if (event.frame.type === 'read.updated') {
        tracker.read(event.frame.data.conversationId, event.frame.data.lastReadSeq)
      } else if (event.frame.type === 'presence') {
        const { userId: id, online: isOnline } = event.frame.data
        presenceSince.current.set(id, isOnline)
        setOnline((now) => {
          const next = new Set(now)
          if (isOnline) next.add(id)
          else next.delete(id)
          return next
        })
        if (!memberIds.current.has(id)) void refresh() // someone who just joined
      }
    })
    const online = () => socket.reconnectNow()
    window.addEventListener('online', online)
    socket.connect()
    return () => {
      window.removeEventListener('online', online)
      unsubscribe()
      socket.close()
    }
  }, [live, refresh, loadPresence, tracker, outboxes])

  if (removed && inDemo) {
    const state: DemoPageState = { notice: 'That demo has ended, or you were removed from it.' }
    return <Navigate to="/demo" replace state={state} />
  }
  if (removed) {
    return <p className="mt-16 text-center text-slate-600">You're no longer a member of this workspace. <Link className="text-blue-700" to="/">Back</Link></p>
  }
  if (missing) {
    return <p className="mt-16 text-center text-slate-600">This workspace doesn't exist, or you're not a member. <Link className="text-blue-700" to="/">Back</Link></p>
  }
  if (!workspace) {
    return <p className="mt-16 text-center text-slate-500">Loading…</p>
  }

  const general = sidebar.find((c) => c.defaultChannel)
  if (!conversationId && !panel && general) {
    return <Navigate to={`/w/${workspaceId}/c/${general.id}`} replace />
  }

  const isOwner = workspace.role === 'OWNER'
  const canInvite = isOwner && !workspace.demo
  const channels = sidebar.filter((c) => c.kind === 'CHANNEL')
  const dms = sidebar.filter((c) => c.kind === 'DM')

  async function openDm(userId: string) {
    const dm = await chat.openDm(workspaceId, userId)
    await refresh()
    navigate(`/w/${workspaceId}/c/${dm.id}`)
  }

  const link = (to: string, label: string, active: boolean) => (
    <Link to={to} className={`block truncate rounded px-2 py-1 text-sm ${active ? 'bg-slate-700 text-white' : 'text-slate-200 hover:bg-slate-800'}`}>
      {label}
    </Link>
  )

  const conversationLink = (c: Conversation) => {
    const active = c.id === conversationId
    const count = active ? 0 : (unread.get(c.id) ?? 0)
    return (
      <Link
        key={c.id}
        to={`/w/${workspaceId}/c/${c.id}`}
        className={`flex items-center rounded px-2 py-1 text-sm ${active ? 'bg-slate-700 text-white' : 'text-slate-200 hover:bg-slate-800'} ${count > 0 ? 'font-semibold text-white' : ''}`}
      >
        {c.otherUser && <OnlineDot online={online.has(c.otherUser.id)} />}
        <span className="min-w-0 flex-1 truncate">{conversationLabel(c)}</span>
        {count > 0 && (
          <span className="ml-2 rounded-full bg-blue-600 px-2 text-xs" aria-label={`${count > 99 ? 'over 99' : count} unread`}>
            {count > 99 ? '99+' : count}
          </span>
        )}
      </Link>
    )
  }

  return (
    <div className="-mx-4 flex h-[calc(100vh-57px)] flex-col">
      {workspace.demo && <DemoBanner />}
      <div className="flex min-h-0 flex-1">
        <nav className="w-60 shrink-0 overflow-y-auto bg-slate-900 p-3">
          <Link to="/" className="block font-semibold text-white">{workspace.name}</Link>
          <p className={`mb-4 text-xs ${liveStatus === 'live' ? 'text-emerald-400' : 'text-amber-400'}`}>
            {liveStatus === 'live' ? '● Live' : liveStatus === 'connecting' ? '○ Connecting…' : '○ Reconnecting…'}
          </p>
          <div className="mb-4">{link(`/w/${workspaceId}/p/search`, 'Search', panel === 'search')}</div>
          <p className="mb-1 text-xs uppercase tracking-wide text-slate-400">Channels</p>
          {channels.map(conversationLink)}
          {link(`/w/${workspaceId}/p/channels`, '+ Browse channels', panel === 'channels')}
          <p className="mb-1 mt-4 text-xs uppercase tracking-wide text-slate-400">Direct messages</p>
          {dms.map(conversationLink)}
          {link(`/w/${workspaceId}/p/members`, 'Members', panel === 'members')}
          {canInvite && link(`/w/${workspaceId}/p/invites`, 'Invite people', panel === 'invites')}
        </nav>
        <div className="min-w-0 flex-1 bg-slate-50">
          {conversationId ? (
            <ConversationView
              key={conversationId}
              conversationId={conversationId}
              live={live}
              outbox={outboxes.of(conversationId)}
              members={members}
              isOwner={isOwner}
              canAttach={!workspace.demo}
              onChanged={() => void refresh()}
              onRead={onRead}
            />
          ) : panel === 'channels' ? (
            <ChannelsPanel workspaceId={workspaceId} isOwner={isOwner} onChanged={refresh} />
          ) : panel === 'members' ? (
            <MembersPanel
              workspaceId={workspaceId}
              members={members}
              online={online}
              currentUserId={userId}
              isOwner={isOwner}
              onOpenDm={(id) => void openDm(id)}
              onChanged={refresh}
            />
          ) : panel === 'search' ? (
            <SearchPanel workspaceId={workspaceId} conversations={sidebar} members={members} />
          ) : panel === 'invites' && canInvite ? (
            <InvitesPanel workspaceId={workspaceId} />
          ) : null}
        </div>
      </div>
    </div>
  )
}
