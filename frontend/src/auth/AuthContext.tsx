import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import { api, ApiError } from '../api/client'

export type CurrentUser = {
  id: string
  email: string
  displayName: string
  /** The account of a demo: gone after 24 hours, and there is no way to sign in to it again. */
  demo: boolean
}

type AuthState = {
  user: CurrentUser | null
  loading: boolean
  login: (email: string, password: string) => Promise<void>
  register: (email: string, password: string, displayName: string) => Promise<void>
  logout: () => Promise<void>
  /** Asks the server again who is signed in, e.g. after the live connection reports the session ended. */
  refresh: () => Promise<void>
}

const AuthContext = createContext<AuthState | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<CurrentUser | null>(null)
  const [loading, setLoading] = useState(true)

  // Ask the server who is signed in. A 401 simply means "nobody".
  const refresh = useCallback(
    () =>
      api<CurrentUser>('/api/auth/me')
        .then(setUser)
        .catch((error: unknown) => {
          if (error instanceof ApiError && error.status === 401) {
            setUser(null)
          } else {
            console.error(error)
          }
        }),
    [],
  )

  useEffect(() => {
    void refresh().finally(() => setLoading(false))
  }, [refresh])

  const login = useCallback(async (email: string, password: string) => {
    setUser(await api<CurrentUser>('/api/auth/login', { method: 'POST', body: { email, password } }))
  }, [])

  const register = useCallback(async (email: string, password: string, displayName: string) => {
    await api<CurrentUser>('/api/auth/register', { method: 'POST', body: { email, password, displayName } })
    setUser(await api<CurrentUser>('/api/auth/login', { method: 'POST', body: { email, password } }))
  }, [])

  const logout = useCallback(async () => {
    await api<void>('/api/auth/logout', { method: 'POST' })
    setUser(null)
  }, [])

  const value = useMemo(
    () => ({ user, loading, login, register, logout, refresh }),
    [user, loading, login, register, logout, refresh],
  )
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

// eslint-disable-next-line react-refresh/only-export-components
export function useAuth(): AuthState {
  const context = useContext(AuthContext)
  if (!context) {
    throw new Error('useAuth must be used inside AuthProvider')
  }
  return context
}
