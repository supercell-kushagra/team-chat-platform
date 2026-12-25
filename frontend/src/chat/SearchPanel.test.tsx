// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { afterEach, expect, it, vi } from 'vitest'
import { chat, type Message } from '../api/chat'
import { SearchPanel } from './SearchPanel'

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

it('makes addresses in the messages found clickable', async () => {
  const found = { id: 'm1', conversationId: 'c1', senderId: 'bob', body: 'the plan: https://chat.example/plan', createdAt: '2026-12-25T00:00:00Z' }
  vi.spyOn(chat, 'search').mockResolvedValue({ messages: [found as Message], next: null })
  render(<SearchPanel workspaceId="w1" conversations={[]} members={[]} />, { wrapper: MemoryRouter })

  fireEvent.change(screen.getByLabelText('Search messages'), { target: { value: 'plan' } })
  fireEvent.click(screen.getByRole('button', { name: 'Search' }))
  const link = await screen.findByRole<HTMLAnchorElement>('link', { name: 'https://chat.example/plan' })
  expect(link.href).toBe('https://chat.example/plan')
})
