import type { ReactNode } from 'react'
import { BrowserRouter, Link, Navigate, Route, Routes, useLocation } from 'react-router'
import { AuthProvider, useAuth } from './auth/AuthContext'
import { rememberReturnTo } from './auth/returnTo'
import { AuthPage } from './pages/AuthPage'
import { JoinPage } from './pages/JoinPage'
import { WorkspacePage } from './pages/WorkspacePage'
import { WorkspacesPage } from './pages/WorkspacesPage'

/** Client-side guard for convenience only; the server checks every request itself. */
function RequireUser({ children }: { children: ReactNode }) {
  const { user, loading } = useAuth()
  const location = useLocation()
  if (loading) {
    return <p className="mt-16 text-center text-slate-500">Loading…</p>
  }
  if (!user) {
    // Come back here after signing in, e.g. to an invite link (path and #token both kept).
    rememberReturnTo(location.pathname + location.hash)
    return <Navigate to="/login" replace />
  }
  return children
}

function Header() {
  const { user, logout } = useAuth()
  return (
    <header className="border-b border-slate-200 bg-white">
      <div className="flex items-center justify-between px-4 py-3">
        <Link to="/" className="text-base font-semibold">Team Chat</Link>
        <div className="flex items-center gap-3 text-sm">
          {user ? (
            <>
              <span className="text-slate-600">{user.displayName}</span>
              <button onClick={() => void logout()} className="rounded border border-slate-300 px-3 py-1">Sign out</button>
            </>
          ) : (
            <Link to="/login" className="rounded border border-slate-300 px-3 py-1">Sign in</Link>
          )}
        </div>
      </div>
    </header>
  )
}

export default function App() {
  return (
    <AuthProvider>
      <BrowserRouter>
        <div className="min-h-screen bg-slate-50 text-slate-900">
          <Header />
          <main className="px-4">
            <Routes>
              <Route path="/" element={<RequireUser><WorkspacesPage /></RequireUser>} />
              <Route path="/join" element={<RequireUser><JoinPage /></RequireUser>} />
              <Route path="/w/:workspaceId" element={<RequireUser><WorkspacePage /></RequireUser>} />
              <Route path="/w/:workspaceId/c/:conversationId" element={<RequireUser><WorkspacePage /></RequireUser>} />
              <Route path="/w/:workspaceId/p/:panel" element={<RequireUser><WorkspacePage /></RequireUser>} />
              <Route path="/login" element={<AuthPage mode="login" />} />
              <Route path="/register" element={<AuthPage mode="register" />} />
              <Route path="*" element={<Navigate to="/" replace />} />
            </Routes>
          </main>
        </div>
      </BrowserRouter>
    </AuthProvider>
  )
}
