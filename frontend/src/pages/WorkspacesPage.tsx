import { useEffect, useState, type FormEvent } from 'react'
import { Link, useNavigate } from 'react-router'
import { ApiError } from '../api/client'
import { chat, type Workspace } from '../api/chat'
import { useAuth } from '../auth/AuthContext'

export function WorkspacesPage() {
  const navigate = useNavigate()
  const { user } = useAuth()
  const [workspaces, setWorkspaces] = useState<Workspace[] | null>(null)
  const [name, setName] = useState('')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    chat.workspaces().then(setWorkspaces).catch(() => setError('Could not load your workspaces'))
  }, [])

  async function create(event: FormEvent) {
    event.preventDefault()
    setError(null)
    try {
      const created = await chat.createWorkspace(name)
      navigate(`/w/${created.id}`)
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not create the workspace')
    }
  }

  return (
    <div className="mx-auto mt-10 max-w-md space-y-6">
      <section>
        <h1 className="mb-3 text-xl font-semibold">Your workspaces</h1>
        {workspaces === null ? (
          <p className="text-slate-500">Loading…</p>
        ) : workspaces.length === 0 ? (
          <p className="text-slate-600">You're not in any workspace yet. Create one, or open an invite link from a teammate.</p>
        ) : (
          <ul className="divide-y divide-slate-200 rounded border border-slate-200 bg-white">
            {workspaces.map((w) => (
              <li key={w.id}>
                <Link to={`/w/${w.id}`} className="flex justify-between px-4 py-3 hover:bg-slate-50">
                  <span className="font-medium">{w.name}</span>
                  <span className="text-xs text-slate-500">{w.role === 'OWNER' ? 'owner' : 'member'}</span>
                </Link>
              </li>
            ))}
          </ul>
        )}
      </section>
      {user?.demo ? (
        <p className="text-sm text-slate-600">With an account of your own you can create workspaces and invite people.</p>
      ) : (
        <form onSubmit={create} className="rounded border border-slate-200 bg-white p-4">
          <h2 className="mb-2 font-semibold">Create a workspace</h2>
          <div className="flex gap-2">
            <input
              className="min-w-0 flex-1 rounded border border-slate-300 px-3 py-2"
              placeholder="Workspace name"
              value={name}
              maxLength={80}
              required
              onChange={(e) => setName(e.target.value)}
            />
            <button className="rounded bg-slate-900 px-4 py-2 text-white">Create</button>
          </div>
          {error && <p className="mt-2 text-sm text-red-700">{error}</p>}
        </form>
      )}
    </div>
  )
}
