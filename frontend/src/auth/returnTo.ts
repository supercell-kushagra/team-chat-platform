/** Where to go after signing in: the page that sent the user to sign in, such as an invite link. */
const KEY = 'returnTo'

export function rememberReturnTo(path: string) {
  sessionStorage.setItem(KEY, path)
}

/** Reads and forgets the saved page. Only same-site paths are honoured, never another origin. */
export function takeReturnTo(): string {
  const path = sessionStorage.getItem(KEY)
  sessionStorage.removeItem(KEY)
  return path && path.startsWith('/') && !path.startsWith('//') ? path : '/'
}
