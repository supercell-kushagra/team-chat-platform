import { api } from './client'

/** visitor: the one who started it. Otherwise this browser joined as a sample teammate. */
export type Demo = { workspaceId: string; endsAt: string; visitor: boolean }

export const demo = {
  /** Signs this browser in as a new demo's visitor, or gives back the demo it is in. */
  start: () => api<Demo>('/api/demo', { method: 'POST' }),
  current: () => api<Demo>('/api/demo'),
  /** For a second browser. A new link replaces the one before. */
  createLink: () => api<{ token: string; teammate: string }>('/api/demo/link', { method: 'POST' }),
  /** Signs this browser in as a sample teammate. */
  join: (token: string) => api<Demo>('/api/demo/join', { method: 'POST', body: { token } }),
}
