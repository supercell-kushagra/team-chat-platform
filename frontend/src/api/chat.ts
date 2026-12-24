import { api } from './client'

export type Role = 'OWNER' | 'MEMBER'

export type Workspace = { id: string; name: string; role: Role; createdAt: string }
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
}

/** lastChangeSeq: the change number this page is up to date with, the starting point for catch-up. */
export type MessagePage = { messages: Message[]; hasMore: boolean; lastChangeSeq: number }

/** Everything changed after a change number. reset: too far behind (over 500), reload the latest page. */
export type Changes = { messages: Message[]; lastChangeSeq: number; reset: boolean }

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

  history: (conversationId: string, before?: number, limit = 50) =>
    api<MessagePage>(
      `/api/conversations/${conversationId}/messages?limit=${limit}${before === undefined ? '' : `&before=${before}`}`,
    ),
  changesAfter: (conversationId: string, after: number) =>
    api<Changes>(`/api/conversations/${conversationId}/messages/changes?after=${after}`),
  send: (conversationId: string, clientMessageId: string, body: string) =>
    api<Message>(`/api/conversations/${conversationId}/messages`, { method: 'POST', body: { clientMessageId, body } }),
  edit: (conversationId: string, messageId: string, body: string) =>
    api<Message>(`/api/conversations/${conversationId}/messages/${messageId}`, { method: 'PATCH', body: { body } }),
  remove: (conversationId: string, messageId: string) =>
    api<void>(`/api/conversations/${conversationId}/messages/${messageId}`, { method: 'DELETE' }),
}

export function conversationLabel(c: Conversation): string {
  return c.kind === 'DM' ? (c.otherUser?.displayName ?? 'Direct message') : `#${c.name}`
}
