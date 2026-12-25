export type Piece = {
  text: string
  /** Where it leads, if it is a link. */
  href?: string
}

/**
 * Starts with http:// or https://, so "javascript:" and the like never become a link. Then come the
 * characters an address is made of: printable ASCII, and letters and digits of any script. Everything
 * else ends it, also the invisible characters that turn the reading direction around.
 */
const ADDRESS = /\bhttps?:\/\/(?:(?![<>"`])[!-~]|[\p{L}\p{M}\p{N}\p{Join_Control}])+/giu

/**
 * Splits a message into plain text and links (PRD 3.5). Put together again, the pieces are the text.
 * Runs whenever messages are drawn, so its time must grow only with the length of the text.
 */
export function splitLinks(text: string): Piece[] {
  const pieces: Piece[] = []
  let done = 0
  for (const { 0: found, index } of text.matchAll(ADDRESS)) {
    const address = found.slice(0, lengthOf(found))
    const href = target(address)
    if (href === null) continue
    if (index > done) pieces.push({ text: text.slice(done, index) })
    pieces.push({ text: address, href })
    done = index + address.length
  }
  if (done < text.length) pieces.push({ text: text.slice(done) })
  return pieces
}

/** "(see https://chat.example/a)." means neither the bracket, which was opened before, nor the full stop. */
function lengthOf(found: string): number {
  let open = 0
  let end = 0
  for (; end < found.length; end++) {
    if ('(['.includes(found[end])) open++
    if (')]'.includes(found[end]) && open-- === 0) break
  }
  while ('.,:;!?\'*'.includes(found[end - 1])) end--
  return end
}

/** The address as the browser reads it, or null if it should stay text. */
function target(address: string): string | null {
  try {
    const url = new URL(address)
    // "https://bank.example@evil.example" opens evil.example: what looks like the site is a user name.
    return url.username || url.password ? null : url.href
  } catch {
    return null
  }
}
