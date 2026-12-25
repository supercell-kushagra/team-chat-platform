import { splitLinks } from './links'

/** The text of a message, with its addresses as links. The rest is text: React escapes it, so a message can never run script (PRD 3.5). */
export function MessageText({ text }: { text: string | null }) {
  return splitLinks(text ?? '').map((piece, i) =>
    piece.href === undefined ? piece.text : (
      // dir: without it, a character earlier in the message could turn the address around, so that it
      // reads as another site. noopener, noreferrer: the site gets no hold of this tab and isn't told about it.
      <a key={i} href={piece.href} dir="ltr" target="_blank" rel="noopener noreferrer" className="text-blue-700 underline">
        {piece.text}
      </a>
    ),
  )
}
