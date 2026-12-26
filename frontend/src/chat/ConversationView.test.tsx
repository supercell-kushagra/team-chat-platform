// @vitest-environment jsdom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { chat, type Attachment, type Conversation, type Message } from '../api/chat'
import { ApiError } from '../api/client'
import type { LiveSocket } from '../realtime/liveSocket'
import { FETCH_AGAIN_MS } from './conversationSync'
import { ConversationView } from './ConversationView'
import { Outbox } from './outbox'

vi.mock('../auth/AuthContext', () => ({ useAuth: () => ({ user: { id: 'me', displayName: 'Asha', email: '' } }) }))

const channel: Conversation = {
  id: 'c1',
  workspaceId: 'w1',
  kind: 'CHANNEL',
  name: 'random',
  privateChannel: false,
  defaultChannel: false,
  archived: false,
  joined: true,
  lastMessageSeq: 2,
  lastReadSeq: 2,
  otherUser: null,
  memberCount: null,
  unreadCount: null,
}

function message(seq: number, senderId: string, body: string): Message {
  return {
    id: `m${seq}`,
    conversationId: 'c1',
    seq,
    changeSeq: seq,
    senderId,
    clientMessageId: `client-${seq}`,
    body,
    deleted: false,
    createdAt: '2026-12-25T00:00:00Z',
    editedAt: null,
  }
}

const mine = message(1, 'me', 'my own')
const bobs = message(2, 'bob', 'from Bob')
const live = { subscribe: () => () => {}, typing: () => {} } as unknown as LiveSocket
const refused = (status: number, detail: string) => new ApiError(status, detail, { detail })
const photo = (id: string): Attachment => ({ id, fileName: `${id}.png`, contentType: 'image/png', sizeBytes: 3 })

/** Shows the conversation as the page does. */
function show(conversation: Partial<Conversation> = {}, { isOwner = false, canAttach = true, covered = false, outbox = new Outbox(() => new Promise(() => {})) } = {}) {
  vi.spyOn(chat, 'conversation').mockResolvedValue({ ...channel, ...conversation })
  const onChanged = vi.fn()
  const view = (
    <ConversationView conversationId="c1" live={live} outbox={outbox} members={[]} isOwner={isOwner} canAttach={canAttach} covered={covered} onChanged={onChanged} onRead={() => {}} />
  )
  const page = render(
    <MemoryRouter initialEntries={['/w/w1/c/c1']}>
      <Routes>
        <Route path="/w/:workspaceId/c/:conversationId" element={view} />
        <Route path="/w/:workspaceId" element={<p>the workspace itself</p>} />
      </Routes>
    </MemoryRouter>,
  )
  return { onChanged, leavePage: page.unmount }
}

/** Shows it and waits until its messages are there. */
async function open(...args: Parameters<typeof show>) {
  const page = show(...args)
  await screen.findByText('my own')
  return page
}

/** The buttons offered on a message. */
const actions = (text: string) =>
  within(screen.getByText(text).closest('li')!).queryAllByRole('button', { hidden: true }).map((b) => b.textContent)

function attach(...names: string[]) {
  const input = document.querySelector('input[type=file]')!
  fireEvent.change(input, { target: { files: names.map((name) => new File(['abc'], name, { type: 'image/png' })) } })
}

describe('ConversationView', () => {
  beforeEach(() => {
    Element.prototype.scrollIntoView = () => {} // not in jsdom
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    vi.spyOn(chat, 'history').mockResolvedValue({ messages: [mine, bobs], hasMore: false, lastChangeSeq: 2 })
    vi.spyOn(chat, 'markRead').mockResolvedValue({ lastReadSeq: 2 })
    vi.spyOn(chat, 'discardUpload').mockResolvedValue(undefined)
  })
  afterEach(() => {
    cleanup()
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('opens by itself when the connection is back, if it was opened while offline', async () => {
    vi.useFakeTimers()
    vi.spyOn(chat, 'conversation').mockRejectedValueOnce(new TypeError('Failed to fetch'))
    show()
    await act(() => vi.advanceTimersByTimeAsync(FETCH_AGAIN_MS - 100))
    screen.getByText('Loading…')
    await act(() => vi.advanceTimersByTimeAsync(100))
    screen.getByText('my own')
    screen.getByRole('button', { name: 'Send' })
  })

  it('shows that older messages did not load only until they do', async () => {
    const page = (messages: Message[], hasMore: boolean) => ({ messages, hasMore, lastChangeSeq: 9 })
    vi.spyOn(chat, 'history')
      .mockResolvedValueOnce(page([{ ...mine, seq: 9 }], true))
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce(page([bobs], false))
    await open()

    fireEvent.click(screen.getByRole('button', { name: 'Load older messages' }))
    await screen.findByText(/Could not load older messages/)
    fireEvent.click(screen.getByRole('button', { name: 'Load older messages' }))
    await screen.findByText('from Bob')
    expect(screen.queryByText(/Could not load older messages/)).toBeNull()
  })

  it('goes back to the workspace after leaving a private channel, which is invisible from then on', async () => {
    const { onChanged } = await open({ privateChannel: true })
    vi.spyOn(chat, 'leave').mockResolvedValue(undefined)
    vi.spyOn(chat, 'conversation').mockRejectedValue(refused(404, 'Conversation not found'))

    fireEvent.click(screen.getByRole('button', { name: 'Leave' }))
    await screen.findByText('the workspace itself')
    expect(onChanged).toHaveBeenCalled() // the sidebar is loaded again
  })

  it('offers to join again after leaving a public channel', async () => {
    const { onChanged } = await open()
    vi.spyOn(chat, 'leave').mockResolvedValue(undefined)
    vi.spyOn(chat, 'conversation').mockResolvedValue({ ...channel, joined: false })
    vi.spyOn(chat, 'history').mockRejectedValue(refused(403, 'Join this channel first'))

    fireEvent.click(screen.getByRole('button', { name: 'Leave' }))
    await screen.findByRole('button', { name: 'Join channel' })
    expect(onChanged).toHaveBeenCalled()
    expect(screen.queryByText('Join this channel first')).toBeNull()
  })

  it('shows why an edit was refused only until it is saved or cancelled', async () => {
    await open()
    const edit = vi.spyOn(chat, 'edit').mockRejectedValue(refused(400, 'Write a message or attach a file'))
    const startEditing = () => fireEvent.click(screen.getByRole('button', { name: 'Edit', hidden: true }))

    startEditing()
    fireEvent.change(screen.getByLabelText('Edit message'), { target: { value: ' ' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByText('Write a message or attach a file')
    expect(screen.getByLabelText<HTMLInputElement>('Edit message').value).toBe(' ') // still open

    edit.mockResolvedValue({ ...mine, changeSeq: 3, body: 'corrected' })
    fireEvent.change(screen.getByLabelText('Edit message'), { target: { value: 'corrected' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByText('corrected')
    expect(screen.queryByText('Write a message or attach a file')).toBeNull()

    edit.mockRejectedValue(refused(429, 'Too many requests. Try again in 3 s'))
    startEditing()
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await screen.findByText('Too many requests. Try again in 3 s')
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(screen.queryByText('Too many requests. Try again in 3 s')).toBeNull()
  })

  it('makes addresses clickable and leaves everything else text, stored or still sending', async () => {
    const body = '<img src=x onerror=alert(1)> is on https://chat.example/a.'
    vi.spyOn(chat, 'history').mockResolvedValue({ messages: [mine, message(2, 'bob', body)], hasMore: false, lastChangeSeq: 2 })
    const outbox = new Outbox(() => new Promise(() => {}))
    outbox.add('https://sending.example', [])
    await open({}, { outbox })

    const [stored, sending] = screen.getAllByRole<HTMLAnchorElement>('link')
    expect(stored.closest('p')!.textContent).toBe(body)
    expect(document.querySelector('img')).toBeNull()
    expect(stored.href).toBe('https://chat.example/a')
    expect(sending.href).toBe('https://sending.example/')
    for (const link of [stored, sending]) {
      expect(link.target).toBe('_blank')
      expect(link.rel).toBe('noopener noreferrer')
      expect(link.dir).toBe('ltr') // so that nothing in the message can turn the address around
    }
  })

  it.each([
    ['a member, in a channel', {}, false, ['Edit', 'Delete'], []],
    ['the owner, in a channel', {}, true, ['Edit', 'Delete'], ['Delete']],
    ['the owner, in an archived channel', { archived: true }, true, ['Delete'], ['Delete']],
    ['a member, in an archived channel', { archived: true }, false, ['Delete'], []],
    ['the owner, in a direct message', { kind: 'DM' as const }, true, ['Edit', 'Delete'], []],
  ])('offers what is allowed: %s', async (_who, conversation, isOwner, onMine, onBobs) => {
    await open(conversation, { isOwner })
    expect(actions('my own')).toEqual(onMine)
    expect(actions('from Bob')).toEqual(onBobs)
  })

  it('deletes an upload that is taken out of the message, even while it is still uploading', async () => {
    await open()
    let finish: (stored: Attachment) => void = () => {}
    vi.spyOn(chat, 'upload').mockResolvedValueOnce(photo('quick')).mockReturnValueOnce(new Promise((resolve) => (finish = resolve)))

    attach('quick.png', 'slow.png')
    await screen.findByText('3 B')
    fireEvent.click(screen.getByRole('button', { name: 'Remove quick.png' }))
    fireEvent.click(screen.getByRole('button', { name: 'Remove slow.png' }))
    expect(chat.discardUpload).toHaveBeenCalledExactlyOnceWith('quick')
    finish(photo('slow'))
    await waitFor(() => expect(chat.discardUpload).toHaveBeenLastCalledWith('slow'))
  })

  it('deletes the files of a message that is never sent, but not of one on its way', async () => {
    vi.spyOn(chat, 'upload').mockImplementation(async (_id, file) => photo(file.name.replace('.png', '')))
    const outbox = new Outbox(() => new Promise(() => {}))
    const { leavePage } = await open({}, { outbox })

    attach('sent.png')
    await screen.findByText('3 B')
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    attach('unsent.png')
    await screen.findByText('3 B')
    leavePage()
    expect(chat.discardUpload).toHaveBeenCalledExactlyOnceWith('unsent')

    // Back again: the message is still on its way.
    await open({}, { outbox })
    screen.getByAltText('sent.png')
    screen.getByText('Sending…')
  })

  it('gives up the files of a failed message when it is discarded', async () => {
    const outbox = new Outbox(() => Promise.reject(refused(409, 'This channel is archived and read-only')))
    outbox.add('with a file', [photo('f1')])
    await open({}, { outbox })
    await screen.findByText(/This channel is archived/)
    fireEvent.click(screen.getByRole('button', { name: 'Discard' }))
    expect(screen.queryByText('with a file')).toBeNull()
    expect(chat.discardUpload).toHaveBeenCalledExactlyOnceWith('f1')
  })
})
