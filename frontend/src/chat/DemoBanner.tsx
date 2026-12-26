import { useEffect, useState } from 'react'
import { ApiError } from '../api/client'
import { demo, type Demo } from '../api/demo'
import { useAuth } from '../auth/AuthContext'

/** Above a demo workspace: what it is, when it ends, and the link that lets a second browser join. */
export function DemoBanner() {
  const { user } = useAuth()
  const [current, setCurrent] = useState<Demo | null>(null)
  const [link, setLink] = useState<{ url: string; teammate: string } | null>(null)
  const [shown, setShown] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    // Without an answer the banner says a little less.
    demo.current().then(setCurrent, () => {})
  }, [])

  async function toggleLink() {
    setError(null)
    if (link) {
      // The same one again: creating another would end the one they may have opened already.
      setShown((now) => !now)
      return
    }
    try {
      const { token, teammate } = await demo.createLink()
      setLink({ url: `${window.location.origin}/demo#${token}`, teammate })
      setShown(true)
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not create the link: check your connection')
    }
  }

  const visitor = current?.visitor === true
  const end = current && new Date(current.endsAt).toLocaleString(undefined, { weekday: 'long', hour: 'numeric', minute: '2-digit' })
  return (
    <div className="border-b border-amber-200 bg-amber-50 px-4 py-2 text-sm text-amber-900">
      <p className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <span>
          {current === null
            ? 'This is a demo.'
            : visitor
              ? "Only you can see this demo. The teammates' messages are scripted."
              : `You are ${user?.displayName} in this demo.`}
          {end && ` It is deleted on ${end}.`}
        </span>
        {visitor && (
          <button className="rounded border border-amber-400 px-2 py-0.5" aria-expanded={shown} onClick={() => void toggleLink()}>
            {shown ? 'Hide the link' : 'Join from a second browser'}
          </button>
        )}
      </p>
      {shown && link && (
        <div className="mt-2 flex flex-wrap items-center gap-2">
          <label htmlFor="demo-link">Open this in another browser, or in a private window, to be {link.teammate} there:</label>
          <input
            id="demo-link"
            readOnly
            className="min-w-60 flex-1 rounded border border-amber-300 bg-white px-2 py-1 text-xs"
            value={link.url}
            onFocus={(e) => e.target.select()}
          />
          <button className="rounded bg-slate-900 px-3 py-1 text-white" onClick={() => void navigator.clipboard.writeText(link.url)}>
            Copy
          </button>
        </div>
      )}
      {error && <p className="mt-1 text-red-700" role="alert">{error}</p>}
    </div>
  )
}
