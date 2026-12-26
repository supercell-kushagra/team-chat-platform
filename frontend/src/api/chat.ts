import { api } from './client'

export type Role = 'OWNER' | 'MEMBER'

/** demo: a visitor's sample workspace, where nobody can be invited and no files attached. */
export type Workspace = { id: string; name: string; role: Role; demo: boolean; createdAt: string }
export type Member = { userId: string; displayName: string; role: Role; joinedAt: string }
export type UserSummary = { id: string; displayName: string }
export type CreatedInvite = { id: string; token: string; expiresAt: string }
export type Invite = { id: string; createdAt: string; expiresAt: string }
export type InvitePreview = { workspaceId: string; workspaceName: string; alreadyMember: boolean }

export type Conversation = {
  id: string
  workspaceId: string
  kind: 'CHANNEL' | 'DM'
  name: string | null
  privateChannel: boolean
  defaultChannel: boolean
  archived: boolean
  joined: boolean
  lastMessageSeq: number
  lastReadSeq: number | null
  otherUser: UserSummary | null
  memberCount: number | null
  /** Sidebar only; stops at 100. */
  unreadCount: number | null
}

export type Attachment = { id: string; fileName: string; contentType: string; sizeBytes: number }

export type Message = {
  id: string
  conversationId: string
  seq: number
  changeSeq: number
  senderId: string
  clientMessageId: string
  body: string | null
  deleted: boolean
  createdAt: string
  editedAt: string | null
  /** Absent only in events from the previous server version, during a deploy. */
  attachments?: Attachment[]
}

/** lastChangeSeq: the change number this page is up to date with, the starting point for catch-up. */
export type MessagePage = { messages: Message[]; hasMore: boolean; lastChangeSeq: number }

/** next: pass it back to get the following page; null on the last one. */
export type SearchPage = { messages: Message[]; next: string | null }

/** Everything changed after a change number. reset: too far behind (over 500), reload the latest page. */
export type Changes = { messages: Message[]; lastChangeSeq: number; reset: boolean }

/** For a file of 5 MB on a slow connection. */
const UPLOAD_TIME_LIMIT_MS = 120_000

export const chat = {
  workspaces: () => api<Workspace[]>('/api/workspaces'),
  workspace: (id: string) => api<Workspace>(`/api/workspaces/${id}`),
  createWorkspace: (name: string) => api<Workspace>('/api/workspaces', { method: 'POST', body: { name } }),
  members: (workspaceId: string) => api<Member[]>(`/api/workspaces/${workspaceId}/members`),
  removeMember: (workspaceId: string, userId: string) =>
    api<void>(`/api/workspaces/${workspaceId}/members/${userId}`, { method: 'DELETE' }),

  createInvite: (workspaceId: string) => api<CreatedInvite>(`/api/workspaces/${workspaceId}/invites`, { method: 'POST' }),
  invites: (workspaceId: string) => api<Invite[]>(`/api/workspaces/${workspaceId}/invites`),
  revokeInvite: (workspaceId: string, inviteId: string) =>
    api<void>(`/api/workspaces/${workspaceId}/invites/${inviteId}`, { method: 'DELETE' }),
  previewInvite: (token: string) => api<InvitePreview>('/api/invites/preview', { method: 'POST', body: { token } }),
  acceptInvite: (token: string) => api<Workspace>('/api/invites/accept', { method: 'POST', body: { token } }),

  sidebar: (workspaceId: string) => api<Conversation[]>(`/api/workspaces/${workspaceId}/conversations`),
  channels: (workspaceId: string) => api<Conversation[]>(`/api/workspaces/${workspaceId}/channels`),
  createChannel: (workspaceId: string, name: string, privateChannel: boolean) =>
    api<Conversation>(`/api/workspaces/${workspaceId}/channels`, { method: 'POST', body: { name, privateChannel } }),
  openDm: (workspaceId: string, userId: string) =>
    api<Conversation>(`/api/workspaces/${workspaceId}/dms`, { method: 'POST', body: { userId } }),
  conversation: (id: string) => api<Conversation>(`/api/conversations/${id}`),
  conversationMembers: (id: string) => api<UserSummary[]>(`/api/conversations/${id}/members`),
  join: (id: string) => api<Conversation>(`/api/conversations/${id}/join`, { method: 'POST' }),
  leave: (id: string) => api<void>(`/api/conversations/${id}/leave`, { method: 'POST' }),
  addToConversation: (id: string, userId: string) =>
    api<void>(`/api/conversations/${id}/members`, { method: 'POST', body: { userId } }),
  archive: (id: string) => api<Conversation>(`/api/conversations/${id}/archive`, { method: 'POST' }),

  markRead: (id: string, seq: number) =>
    api<{ lastReadSeq: number }>(`/api/conversations/${id}/read`, { method: 'POST', body: { seq } }),
  presence: (workspaceId: string) => api<{ online: string[] }>(`/api/workspaces/${workspaceId}/presence`),

  search: (workspaceId: string, words: string, before: string | null) =>
    api<SearchPage>(
      `/api/workspaces/${workspaceId}/search?q=${encodeURIComponent(words)}${before === null ? '' : `&before=${encodeURIComponent(before)}`}`,
    ),

  history: (conversationId: string, before?: number, limit = 50) =>
    api<MessagePage>(
      `/api/conversations/${conversationId}/messages?limit=${limit}${before === undefined ? '' : `&before=${before}`}`,
    ),
  changesAfter: (conversationId: string, after: number) =>
    api<Changes>(`/api/conversations/${conversationId}/messages/changes?after=${after}`),
  send: (conversationId: string, clientMessageId: string, body: string, attachmentIds: readonly string[]) =>
    api<Message>(`/api/conversations/${conversationId}/messages`, { method: 'POST', body: { clientMessageId, body, attachmentIds } }),
  upload: (conversationId: string, file: File) => {
    const form = new FormData()
    form.append('file', file)
    return api<Attachment>(`/api/conversations/${conversationId}/attachments`, {
      method: 'POST',
      body: form,
      timeLimit: UPLOAD_TIME_LIMIT_MS,
    })
  },
  /** Takes back an upload that was not sent. One that was sent stays. */
  discardUpload: (attachmentId: string) => api<void>(`/api/attachments/${attachmentId}`, { method: 'DELETE' }),
  edit: (conversationId: string, messageId: string, body: string) =>
    api<Message>(`/api/conversations/${conversationId}/messages/${messageId}`, { method: 'PATCH', body: { body } }),
  remove: (conversationId: string, messageId: string) =>
    api<void>(`/api/conversations/${conversationId}/messages/${messageId}`, { method: 'DELETE' }),
}

export function conversationLabel(c: Conversation): string {
  return c.kind === 'DM' ? (c.otherUser?.displayName ?? 'Direct message') : `#${c.name}`
}
