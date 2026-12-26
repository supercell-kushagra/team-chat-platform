import type { Attachment } from '../api/chat'
import { fileSize } from './files'

/**
 * The files of a message. The address is our API, which checks membership and redirects to a link
 * valid for five minutes, so nothing here can go stale.
 */
export function Attachments({ files }: { files: readonly Attachment[] }) {
  if (files.length === 0) return null
  return (
    <div className="mt-1 flex flex-wrap items-start gap-2">
      {files.map((f) => {
        const url = `/api/attachments/${f.id}`
        return f.contentType.startsWith('image/') ? (
          <a key={f.id} href={url} target="_blank" rel="noopener noreferrer" title={f.fileName} className="max-w-[min(20rem,100%)]">
            {/* A fixed height, so that images loading late don't push the messages around. */}
            <img src={url} alt={f.fileName} loading="lazy" className="h-40 max-w-full rounded border border-slate-200 bg-slate-100 object-contain" />
          </a>
        ) : (
          <a key={f.id} href={url} className="flex max-w-full items-center gap-2 rounded border border-slate-300 bg-white px-3 py-2 text-sm text-blue-700">
            <span className="min-w-0 max-w-60 truncate">{f.fileName}</span>
            <span className="shrink-0 text-xs text-slate-500">PDF, {fileSize(f.sizeBytes)}</span>
          </a>
        )
      })}
    </div>
  )
}
