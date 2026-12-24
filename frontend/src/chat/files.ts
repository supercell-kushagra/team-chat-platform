/** The server's rules for attachments (PRD 3.8), checked here first so the answer is immediate. */
export const MAX_FILES = 4
export const MAX_FILE_BYTES = 5 * 1024 * 1024
export const ACCEPTED_TYPES = ['image/png', 'image/jpeg', 'image/webp', 'image/gif', 'application/pdf']

/**
 * Why this file can't be attached, or null. The server decides for itself from the file's own bytes;
 * this only spares people a pointless upload.
 */
export function refusal(file: { type: string; size: number }): string | null {
  if (!ACCEPTED_TYPES.includes(file.type)) return 'Only PNG, JPEG, WebP and GIF images and PDF files can be attached'
  if (file.size > MAX_FILE_BYTES) return 'A file can be at most 5 MB'
  if (file.size === 0) return 'The file is empty'
  return null
}

export function fileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  // From 1023.5 KB up, rounding would show "1024 KB".
  if (bytes < 1023.5 * 1024) return `${Math.round(bytes / 1024)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}
