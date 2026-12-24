import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router'
import { ApiError } from '../api/client'
import { chat, type InvitePreview } from '../api/chat'

/**
 * Invite links look like /join#<token>. The part after # is never sent to any server, so the token
 * stays out of access logs; this page reads it and sends it in a request body instead.
 */
export function JoinPage() {
  const navigate = useNavigate()
  const token = window.location.hash.slice(1)
  const [preview, setPreview] = useState<InvitePreview | null>(null)
  const [error, setError] = useState<string | null>(token ? null : 'This invite link is incomplete.')

  useEffect(() => {
    if (!token) return
    chat.previewInvite(token).then(setPreview).catch((err: unknown) => {
      setError(err instanceof ApiError ? err.message : 'Could not open this invite')
    })
  }, [token])

  async function accept() {
    try {
      const workspace = await chat.acceptInvite(token)
      navigate(`/w/${workspace.id}`, { replace: true })
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not join')
    }
  }

  return (
    <div className="mx-auto mt-16 max-w-sm rounded-lg border border-slate-200 bg-white p-6 text-center shadow-sm">
      {error ? (
        <p className="text-red-700">{error}</p>
      ) : !preview ? (
        <p className="text-slate-500">Checking the invite…</p>
      ) : (
        <>
          <p className="text-slate-600">You've been invited to</p>
          <h1 className="mt-1 text-xl font-semibold">{preview.workspaceName}</h1>
          <button className="mt-4 rounded bg-slate-900 px-4 py-2 text-white" onClick={() => void accept()}>
            {preview.alreadyMember ? 'Open workspace' : 'Join workspace'}
          </button>
        </>
      )}
    </div>
  )
}
