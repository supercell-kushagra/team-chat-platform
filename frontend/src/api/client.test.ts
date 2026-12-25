// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api, ApiError, isTransient } from './client'

/** A connection that swallows everything: the request ends only when its signal says so. */
const silence = vi.fn(
  (_path: string, { signal }: RequestInit) =>
    new Promise<Response>((_, reject) => signal!.addEventListener('abort', () => reject(signal!.reason))),
)

describe('api', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
    silence.mockClear()
    document.cookie = 'XSRF-TOKEN=; max-age=0'
  })

  it('gives up on a request that gets no answer, which is worth retrying', async () => {
    vi.stubGlobal('fetch', silence)
    document.cookie = 'XSRF-TOKEN=token'
    const error = await api('/api/x', { method: 'POST', timeLimit: 20 }).catch((e: unknown) => e)
    expect(error).toHaveProperty('name', 'TimeoutError')
    expect(isTransient(error)).toBe(true)
  })

  it('has a time limit even if none is asked for, and for fetching the token too', async () => {
    vi.stubGlobal('fetch', silence)
    void api('/api/x')
    void api('/api/y', { method: 'POST' })
    expect(silence.mock.calls.map(([path, init]) => [path, init.signal instanceof AbortSignal])).toEqual([
      ['/api/x', true],
      ['/api/auth/csrf', true],
    ])
  })
})

describe('isTransient', () => {
  it('is about whether the app itself has answered', () => {
    expect([502, 503, 504].map((status) => isTransient(new ApiError(status, '', null)))).toEqual([true, true, true])
    expect([400, 403, 404, 409, 429, 500].some((status) => isTransient(new ApiError(status, '', null)))).toBe(false)
    expect(isTransient(new TypeError('Failed to fetch'))).toBe(true)
  })
})
