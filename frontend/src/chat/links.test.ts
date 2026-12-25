import { describe, expect, it } from 'vitest'
import { splitLinks } from './links'

/** The links in a text, as they are shown. Nothing of the text may get lost on the way. */
function links(text: string): string[] {
  const pieces = splitLinks(text)
  expect(pieces.map((p) => p.text).join('')).toBe(text)
  return pieces.filter((p) => p.href !== undefined).map((p) => p.text)
}

describe('splitLinks', () => {
  it('finds every address, wherever it stands', () => {
    expect(splitLinks('see https://a.example/x?q=1#top, then\nHTTP://B.example')).toEqual([
      { text: 'see ' },
      { text: 'https://a.example/x?q=1#top', href: 'https://a.example/x?q=1#top' },
      { text: ', then\n' },
      { text: 'HTTP://B.example', href: 'http://b.example/' },
    ])
    expect(splitLinks('no address')).toEqual([{ text: 'no address' }])
    expect(splitLinks('')).toEqual([])
  })

  it.each([
    'Look: https://a.example/x.',
    'Did you see https://a.example/x?!',
    '(https://a.example/x)',
    '[it is on https://a.example/x.]',
    '[Markdown](https://a.example/x), too',
    'f(https://a.example/x)[0]',
    "'https://a.example/x'",
    '"https://a.example/x"',
    '“https://a.example/x”',
    '`https://a.example/x`',
    '<https://a.example/x>',
    '*https://a.example/x*',
    'यह देखो https://a.example/x।',
    'https://a.example/x🎉',
    'https://a.example/x\u202Egnp.exe', // would show as "exe.png"
  ])('leaves out what is not part of the address: %s', (text) => {
    expect(links(text)).toEqual(['https://a.example/x'])
  })

  it.each([
    'https://en.wikipedia.org/wiki/Java_(programming_language)',
    'https://hi.wikipedia.org/wiki/शक्\u200Dति',
    'https://a.example/watch?v=-a_b-c_',
    "https://a.example/it's/a,b;c/{id}|[1]/",
    'http://localhost:3000',
    'http://[::1]:8080/',
  ])('keeps the whole address: %s', (address) => {
    expect(links(address)).toEqual([address])
  })

  it.each([
    'javascript:alert(1)',
    'javascript://a.example/%0aalert(1)',
    'data:text/html,<script>alert(1)</script>',
    'file:///etc/passwd',
    'nothttps://a.example',
    'www.a.example',
    'https://',
    'https://...',
    'https://a.example:99999',
    'https://bank.example@evil.example/', // opens evil.example
    'https://bank.example:x@evil.example/',
  ])('does not make a link of %s', (text) => {
    expect(links(text)).toEqual([])
  })

  // Every member can send such a message, and it is split again each time the others' pages are drawn.
  it('is quick even with a message made to be slow', () => {
    const nasty = ['()'.repeat(1950), '.'.repeat(3900) + 'a'].map((s) => 'https://a.example/' + s)
    const start = performance.now()
    for (let i = 0; i < 300; i++) nasty.forEach(splitLinks)
    expect(performance.now() - start).toBeLessThan(500)
  })
})
