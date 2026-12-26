import { useEffect, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router'
import { ApiError } from '../api/client'
import { demo, type Demo } from '../api/demo'
import { useAuth } from '../auth/AuthContext'

/**
 * What a page hands over when it sends someone here. leave: end this browser's sign-in to the demo.
 * notice: why they are here.
 */
export type DemoPageState = { leave?: boolean; notice?: string } | null

const NO_ANSWER = 'No answer from the server. Please try again.'

/**
 * /demo starts a demo, or leads back to the one this browser is in. /demo#<token> is the link for a
 * second browser, which joins the same demo as a teammate. As in an invite link, the part after # is never
 * sent to any server.
 */
export function DemoPage() {
  const { user, loading, refresh, logout } = useAuth()
  const navigate = useNavigate()
  const location = useLocation()
  const token = location.hash.slice(1)
  const { leave = false, notice } = (location.state as DemoPageState) ?? {}
  /** The demo this browser is in already: null while unknown, 'none' if it is over. */
  const [current, setCurrent] = useState<Demo | 'none' | null>(null)
  const [working, setWorking] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const demoUserId = user?.demo ? user.id : null

  useEffect(() => {
    if (demoUserId === null) return
    if (leave) {
      // Forgets "leave" too, or the next demo started here would be left at once.
      logout().then(() => navigate('/demo', { replace: true }), () => setError(NO_ANSWER))
      return
    }
    let left = false
    demo.current().then(
      (found) => {
        if (left) return
        // Someone who opens the link for the second browser in their first one should learn why it does nothing.
        if (token && found.visitor) setCurrent(found)
        else navigate(`/w/${found.workspaceId}`, { replace: true })
      },
      () => {
        if (left) return
        setCurrent('none')
        void refresh() // if it is over, so is the sign-in to it
      },
    )
    return () => {
      left = true
    }
  }, [demoUserId, leave, token, navigate, refresh, logout])

  /** Both ways sign this browser in. */
  async function enter() {
    setError(null)
    setWorking(true)
    try {
      const entered = await (token ? demo.join(token) : demo.start())
      await refresh()
      navigate(`/w/${entered.workspaceId}`, { replace: true })
    } catch (err) {
      setError(errorText(err))
      setWorking(false)
    }
  }

  function errorText(err: unknown): string {
    if (!(err instanceof ApiError)) return NO_ANSWER
    if (err.status !== 429) return err.message
    return token
      ? 'That was a lot of tries. Please wait a minute.'
      : 'Many demos were started from your network today. Please try again later.'
  }

  const button = 'mt-4 inline-block rounded bg-slate-900 px-4 py-2 text-white disabled:opacity-50'
  let content
  if (loading || (demoUserId !== null && current === null)) {
    content = <p className="text-slate-500">Loading…</p>
  } else if (user && !user.demo) {
    content = (
      <>
        <p className="text-slate-600">
          You're signed in as {user.displayName}. The demo signs you in with an account of its own, so{' '}
          {token ? 'open this link in another browser or in a private window, or sign out here first.' : 'sign out first.'}
        </p>
        <button className={button} onClick={() => logout().catch(() => setError(NO_ANSWER))}>Sign out</button>
      </>
    )
  } else if (current && current !== 'none') {
    content = (
      <>
        <p className="text-slate-600">
          This link is for a second browser, and this is the one you started the demo in. Open the link in another browser
          or in a private window: then you can chat with yourself.
        </p>
        <Link className={button} to={`/w/${current.workspaceId}`}>Back to the demo</Link>
      </>
    )
  } else {
    content = (
      <>
        <p className="text-slate-600">
          {token
            ? 'Join this demo as one of the sample teammates, and chat with the person in the other browser.'
            : 'You get a sample workspace of your own, with three teammates who type and answer. They are only a script, and nobody else can see what you write. After 24 hours it is all deleted.'}
        </p>
        <button className={button} disabled={working} onClick={() => void enter()}>
          {working ? 'One moment…' : token ? 'Join the demo' : 'Start the demo'}
        </button>
      </>
    )
  }

  return (
    <div className="mx-auto mt-16 max-w-md rounded-lg border border-slate-200 bg-white p-6 text-center shadow-sm">
      <h1 className="mb-3 text-xl font-semibold">{token ? 'Join the demo' : 'Try the demo'}</h1>
      {notice && <p className="mb-3 rounded bg-amber-50 px-3 py-2 text-sm text-amber-800">{notice}</p>}
      {content}
      {error && <p className="mt-3 text-sm text-red-700" role="alert">{error}</p>}
    </div>
  )
}
