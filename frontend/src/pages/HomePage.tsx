import { useAuth } from '../auth/AuthContext'

/** Placeholder until the workspace slice (build step 2) adds workspaces and channels. */
export function HomePage() {
  const { user } = useAuth()
  return (
    <div className="mx-auto mt-16 max-w-md text-center">
      <h1 className="text-xl font-semibold">Welcome, {user?.displayName}</h1>
      <p className="mt-2 text-slate-600">Workspaces and channels arrive in the next step.</p>
    </div>
  )
}
