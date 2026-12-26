import { useState, type FormEvent } from 'react'
import { Link, Navigate } from 'react-router'
import { ApiError } from '../api/client'
import { useAuth } from '../auth/AuthContext'
import { takeReturnTo } from '../auth/returnTo'

type Mode = 'login' | 'register'

export function AuthPage({ mode }: { mode: Mode }) {
  const { user, login, register } = useAuth()
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [displayName, setDisplayName] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [submitting, setSubmitting] = useState(false)

  if (user) {
    return <Navigate to={takeReturnTo()} replace />
  }

  async function onSubmit(event: FormEvent) {
    event.preventDefault()
    setError(null)
    setSubmitting(true)
    try {
      if (mode === 'login') {
        await login(email, password)
      } else {
        await register(email, password, displayName)
      }
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Something went wrong. Please try again.')
    } finally {
      setSubmitting(false)
    }
  }

  const isLogin = mode === 'login'
  return (
    <div className="mx-auto mt-16 max-w-sm rounded-lg border border-slate-200 bg-white p-6 shadow-sm">
      <h1 className="mb-4 text-xl font-semibold">{isLogin ? 'Sign in' : 'Create an account'}</h1>
      <form onSubmit={onSubmit} className="space-y-3">
        {!isLogin && (
          <label className="block text-sm">
            Name
            <input
              className="mt-1 w-full rounded border border-slate-300 px-3 py-2"
              value={displayName}
              onChange={(e) => setDisplayName(e.target.value)}
              required
              maxLength={100}
            />
          </label>
        )}
        <label className="block text-sm">
          Email
          <input
            type="email"
            className="mt-1 w-full rounded border border-slate-300 px-3 py-2"
            value={email}
            onChange={(e) => setEmail(e.target.value)}
            required
            autoComplete="email"
          />
        </label>
        <label className="block text-sm">
          Password
          <input
            type="password"
            className="mt-1 w-full rounded border border-slate-300 px-3 py-2"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            required
            minLength={isLogin ? undefined : 8}
            maxLength={72}
            autoComplete={isLogin ? 'current-password' : 'new-password'}
          />
        </label>
        {error && <p className="text-sm text-red-600" role="alert">{error}</p>}
        <button
          type="submit"
          disabled={submitting}
          className="w-full rounded bg-slate-900 px-4 py-2 text-white disabled:opacity-50"
        >
          {submitting ? 'Please wait…' : isLogin ? 'Sign in' : 'Create account'}
        </button>
      </form>
      <p className="mt-4 text-sm text-slate-600">
        {isLogin ? (
          <>No account? <Link className="underline" to="/register">Create one</Link></>
        ) : (
          <>Already registered? <Link className="underline" to="/login">Sign in</Link></>
        )}
      </p>
      <p className="mt-2 text-sm text-slate-600">
        Just looking? <Link className="underline" to="/demo">Try the demo</Link>, no account needed.
      </p>
    </div>
  )
}
