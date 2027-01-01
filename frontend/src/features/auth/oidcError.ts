/**
 * The code of the failed browser flow (`/?oidc_error=<CODE>`), kept outside React state: when /auth/me settles,
 * the language switch remounts the whole tree, and the address bar is already cleaned by then. Only the code is
 * kept, so the text is translated at render time in the language that applies then.
 */
let capturedOidcCode: string | null = null

/** Forgets the captured code (once a user is signed in, and between tests). */
export function discardOidcError() {
  capturedOidcCode = null
}

/** Idempotent read, so StrictMode's double-invoked state initializer is harmless. */
export function readOidcCode(): string | null {
  try {
    const code = new URLSearchParams(window.location.search).get('oidc_error')
    if (code !== null) capturedOidcCode = code
  } catch {
    // No readable address bar: fall back to what was captured earlier.
  }
  return capturedOidcCode
}
