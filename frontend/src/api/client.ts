/**
 * Small fetch wrapper for the backend API.
 *
 * Authentication uses the server-side session cookie, which the browser sends automatically
 * because the app and API share one origin. State-changing requests must also carry the CSRF
 * token: Spring Security puts it in the readable XSRF-TOKEN cookie and expects it back in the
 * X-XSRF-TOKEN header.
 */

export type ProblemDetail = {
  status?: number
  title?: string
  detail?: string
}

export class ApiError extends Error {
  readonly status: number
  readonly problem: ProblemDetail | null
  /** Seconds to wait, on a 429. */
  readonly retryAfter: number | null

  constructor(status: number, message: string, problem: ProblemDetail | null, retryAfter: number | null = null) {
    super(message)
    this.status = status
    this.problem = problem
    this.retryAfter = retryAfter
  }
}

/** No answer at all, or the proxy saying the app is unavailable: worth trying again. */
export function isTransient(error: unknown): boolean {
  return !(error instanceof ApiError) || error.status === 502 || error.status === 503 || error.status === 504
}

/**
 * A request without an answer after this long has failed. Without a limit it could hang for ever, e.g.
 * after a laptop wakes up, and whatever waits for it would too.
 */
export const TIME_LIMIT_MS = 15_000

function readCookie(name: string): string | null {
  const match = document.cookie.split('; ').find((part) => part.startsWith(`${name}=`))
  return match ? decodeURIComponent(match.slice(name.length + 1)) : null
}

async function ensureCsrfToken(signal: AbortSignal): Promise<string> {
  let token = readCookie('XSRF-TOKEN')
  if (!token) {
    await fetch('/api/auth/csrf', { credentials: 'same-origin', signal })
    token = readCookie('XSRF-TOKEN')
  }
  return token ?? ''
}

type RequestOptions = {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  body?: unknown
  /** In milliseconds, for the whole request. */
  timeLimit?: number
}

export async function api<T>(path: string, { method = 'GET', body, timeLimit = TIME_LIMIT_MS }: RequestOptions = {}): Promise<T> {
  const signal = AbortSignal.timeout(timeLimit)
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (method !== 'GET') {
    headers['X-XSRF-TOKEN'] = await ensureCsrfToken(signal)
  }
  const isForm = body instanceof FormData
  if (body !== undefined && !isForm) {
    headers['Content-Type'] = 'application/json'
  }
  // For a file, the browser writes the Content-Type itself: it contains the separator it chose.
  const payload = body === undefined || isForm ? body : JSON.stringify(body)

  const response = await fetch(path, {
    method,
    headers,
    body: payload as BodyInit | undefined,
    credentials: 'same-origin',
    signal,
  })

  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as ProblemDetail | null
    const retryAfter = response.headers.get('Retry-After')
    throw new ApiError(
      response.status,
      problem?.detail ?? response.statusText,
      problem,
      retryAfter === null ? null : Number(retryAfter),
    )
  }
  if (response.status === 204) {
    return undefined as T
  }
  return (await response.json()) as T
}
