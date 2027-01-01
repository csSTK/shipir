import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { focusManager } from '@tanstack/react-query'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../shared/api/client.ts'
import { applyLanguage } from '../shared/i18n/index.ts'
import { discardOidcError } from '../features/auth/oidcError.ts'
import { App } from './App.tsx'
import { queryClient } from './queryClient.ts'

vi.mock('../features/containers/exec/ContainerConsolePage.tsx', () => ({ ContainerConsolePage: () => <h1>Console page</h1> }))
vi.mock('../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../shared/api/client.ts')>()),
  apiFetch: vi.fn(),
}))

const apiFetchMock = vi.mocked(apiFetch)

function route(handlers: Record<string, () => unknown>) {
  apiFetchMock.mockImplementation(async (path, options) => {
    const handler = handlers[`${options?.method ?? 'GET'} ${path}`]
    if (!handler) throw new Error(`unexpected call ${options?.method ?? 'GET'} ${path}`)
    return handler() as never
  })
}

const unauthorized = () => {
  throw new ApiError(401, 'unauthorized')
}

beforeEach(() => queryClient.clear())
afterEach(() => {
  cleanup()
  applyLanguage('en')
  discardOidcError()
  window.history.replaceState(null, '', '/')
  vi.resetAllMocks()
})

describe('App language', () => {
  const user = { username: 'admin', role: 'ADMIN', setupRequired: false }
  const shell = { 'GET /hosts/overview': () => [] }

  it('shows the app in the language the user chose', async () => {
    route({ ...shell, 'GET /auth/me': () => ({ ...user, locale: 'de' }) })
    render(<App />)

    expect(await screen.findByRole('link', { name: 'Umgebungen' })).toBeInTheDocument()
    expect(document.documentElement.lang).toBe('de')
  })

  it('falls back to the browser language while the user has chosen none', async () => {
    route({ ...shell, 'GET /auth/me': () => ({ ...user, locale: null }) })
    render(<App />)

    expect(await screen.findByRole('link', { name: 'Environments' })).toBeInTheDocument()
  })
})

describe('App language without a session', () => {
  afterEach(() => vi.unstubAllGlobals())
  const germanBrowser = () => vi.spyOn(navigator, 'languages', 'get').mockReturnValue(['de-DE'])

  it('shows the login page in the browser language', async () => {
    germanBrowser()
    route({ 'GET /auth/me': unauthorized })
    render(<App />)

    expect(await screen.findByLabelText('Benutzername')).toBeInTheDocument()
  })

  it('falls back to the browser language after the user logs out', async () => {
    germanBrowser()
    let loggedIn = true
    route({
      'GET /auth/me': () => (loggedIn ? { username: 'admin', role: 'ADMIN', setupRequired: false, locale: 'en' } : unauthorized()),
      'GET /hosts/overview': () => [],
      'POST /auth/logout': () => {
        loggedIn = false
      },
    })
    render(<App />)
    expect(await screen.findByRole('link', { name: 'Environments' })).toBeInTheDocument()

    const trigger = screen.getByRole('button', { name: /admin/ })
    trigger.focus()
    fireEvent.keyDown(trigger, { key: 'Enter' })
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Sign out' }))

    expect(await screen.findByLabelText('Benutzername')).toBeInTheDocument()
  })
})

describe('App sign-in error from single sign-on', () => {
  afterEach(() => vi.restoreAllMocks())

  it.each([
    ['de-DE', /Deine Gruppen geben dir keinen Zugriff/],
    ['en-US', /Your groups do not give you access/],
  ])('keeps the reason for a failed sign-in for a browser in %s', async (language, message) => {
    vi.spyOn(navigator, 'languages', 'get').mockReturnValue([language])
    window.history.replaceState(null, '', '/?oidc_error=ROLE_DENIED')
    route({ 'GET /auth/me': unauthorized })
    render(<App />)

    expect(await screen.findByText(message)).toBeInTheDocument()
    expect(window.location.search).toBe('')
  })
})

describe('App sign-in error after signing in', () => {
  it('shows no stale single sign-on error on the login page after signing in and out', async () => {
    window.history.replaceState(null, '', '/?oidc_error=ROLE_DENIED')
    let loggedIn = false
    const me = { username: 'admin', role: 'ADMIN', setupRequired: false, locale: 'en' }
    route({
      'GET /auth/me': () => (loggedIn ? me : unauthorized()),
      'GET /auth/oidc/config': () => ({ enabled: false }),
      'GET /auth/password-reset': () => ({ available: false }),
      'POST /auth/login': () => {
        loggedIn = true
        return me
      },
      'GET /hosts/overview': () => [],
      'POST /auth/logout': () => {
        loggedIn = false
      },
    })
    render(<App />)
    expect(await screen.findByText(/Your groups do not give you access/)).toBeInTheDocument()

    fireEvent.change(await screen.findByLabelText('Username'), { target: { value: 'admin' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'secret' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    const trigger = await screen.findByRole('button', { name: /admin/ })
    trigger.focus()
    fireEvent.keyDown(trigger, { key: 'Enter' })
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Sign out' }))

    expect(await screen.findByLabelText('Username')).toBeInTheDocument()
    expect(screen.queryByText(/Your groups do not give you access/)).not.toBeInTheDocument()
  })
})

describe('App auth gate', () => {
  it('renders the login page when /me answers 401', async () => {
    route({ 'GET /auth/me': unauthorized })
    render(<App />)

    expect(await screen.findByLabelText('Username')).toBeInTheDocument()
    expect(screen.getByLabelText('Password')).toBeInTheDocument()
  })

  it('shows the app after a successful login', async () => {
    route({
      'GET /auth/me': unauthorized,
      'POST /auth/login': () => ({ username: 'admin', role: 'ADMIN', setupRequired: false }),
    })
    render(<App />)

    fireEvent.change(await screen.findByLabelText('Username'), { target: { value: 'admin' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'secret' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    expect(await screen.findByRole('link', { name: 'Shipir' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /admin/ })).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/auth/login', {
      method: 'POST',
      body: { username: 'admin', password: 'secret' },
    })
  })

  it('shows a generic error and keeps the username on a 401 login', async () => {
    route({
      'GET /auth/me': unauthorized,
      'POST /auth/login': unauthorized,
    })
    render(<App />)

    fireEvent.change(await screen.findByLabelText('Username'), { target: { value: 'admin' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'wrong' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Invalid username or password')
    expect(screen.getByLabelText('Username')).toHaveValue('admin')
    expect(screen.getByRole('button', { name: 'Sign in' })).toBeEnabled()
  })

  it('disables the form while the login is pending', async () => {
    route({ 'GET /auth/me': unauthorized, 'POST /auth/login': () => new Promise(() => {}) })
    render(<App />)

    fireEvent.change(await screen.findByLabelText('Username'), { target: { value: 'admin' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'x' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    await waitFor(() => expect(screen.getByRole('button', { name: 'Signing in…' })).toBeDisabled())
    expect(screen.getByLabelText('Username')).toBeDisabled()
  })

  it('renders the setup page, not the app, while setupRequired', async () => {
    route({ 'GET /auth/me': () => ({ username: 'admin', role: 'ADMIN', setupRequired: true }) })
    render(<App />)

    expect(await screen.findByLabelText('New password')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Sign out' })).not.toBeInTheDocument()
  })

  it('returns to the login page after sign out', async () => {
    let signedIn = true
    route({
      'GET /auth/me': () => {
        if (!signedIn) return unauthorized()
        return { username: 'admin', role: 'ADMIN', setupRequired: false }
      },
      'POST /auth/logout': () => {
        signedIn = false
      },
    })
    render(<App />)

    const trigger = await screen.findByRole('button', { name: /admin/ })
    trigger.focus()
    fireEvent.keyDown(trigger, { key: 'Enter' })
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Sign out' }))
    expect(await screen.findByLabelText('Username')).toBeInTheDocument()
  })

  it('shows a not-allowed message for non-admins on /settings/*', async () => {
    window.history.pushState({}, '', '/settings/retention')
    route({ 'GET /auth/me': () => ({ username: 'v', role: 'VIEWER', setupRequired: false }) })
    render(<App />)

    expect(await screen.findByText(/not allowed to view/i)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Retention' })).not.toBeInTheDocument()
    window.history.pushState({}, '', '/')
  })

  it('shows the settings placeholder to admins', async () => {
    window.history.pushState({}, '', '/settings/retention')
    route({ 'GET /auth/me': () => ({ username: 'a', role: 'ADMIN', setupRequired: false }) })
    render(<App />)

    expect(await screen.findByRole('heading', { name: 'Retention' })).toBeInTheDocument()
    window.history.pushState({}, '', '/')
  })
})

describe('console route gate', () => {
  afterEach(() => window.history.pushState({}, '', '/'))

  const capabilityCalls = () => apiFetchMock.mock.calls.map((c) => c[0]).filter((p) => p === '/exec/capabilities')

  const hostScope = { hostOperable: true, operableProjects: [] as string[] }
  const containers = [{ id: 'c1', name: 'web', composeProject: 'shop' }]

  function routeAs(role: string, capabilities: () => unknown, scope: () => unknown = () => hostScope) {
    window.history.pushState({}, '', '/environments/h1/containers/c1/console')
    route({
      'GET /auth/me': () => ({ username: 'u', role, setupRequired: false }),
      'GET /hosts/overview': () => [],
      'GET /exec/capabilities': capabilities,
      'GET /exec/access?hostId=h1': scope,
      'GET /hosts/h1/containers': () => containers,
    })
  }

  it.each([
    ['VIEWER', false],
    ['VIEWER', true],
    ['OPERATOR', false],
  ])('shows not-allowed to a %s when operator exec is %s', async (role, operatorEnabled) => {
    routeAs(role, () => ({ operatorEnabled }))
    render(<App />)

    expect(await screen.findByText(/not allowed to view/i)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Console page' })).not.toBeInTheDocument()
    if (role === 'VIEWER') expect(capabilityCalls()).toEqual([])
  })

  it('opens the console page for an OPERATOR when operator exec is enabled', async () => {
    routeAs('OPERATOR', () => ({ operatorEnabled: true }))
    render(<App />)

    expect(await screen.findByRole('heading', { name: 'Console page' })).toBeInTheDocument()
  })

  it('shows not-allowed to an OPERATOR without OPERATE on the host or any deployment', async () => {
    routeAs('OPERATOR', () => ({ operatorEnabled: true }), () => ({ hostOperable: false, operableProjects: [] }))
    render(<App />)

    expect(await screen.findByText(/not allowed to view/i)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Console page' })).not.toBeInTheDocument()
  })

  it('shows not-allowed to an OPERATOR who may operate only another deployment than the container\'s', async () => {
    routeAs('OPERATOR', () => ({ operatorEnabled: true }), () => ({ hostOperable: false, operableProjects: ['other'] }))
    render(<App />)

    expect(await screen.findByText(/not allowed to view/i)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Console page' })).not.toBeInTheDocument()
  })

  it('opens the console for an OPERATOR with OPERATE on the container\'s deployment', async () => {
    routeAs('OPERATOR', () => ({ operatorEnabled: true }), () => ({ hostOperable: false, operableProjects: ['shop'] }))
    render(<App />)

    expect(await screen.findByRole('heading', { name: 'Console page' })).toBeInTheDocument()
  })

  it('opens the console for an ADMIN without asking for the per-host scope', async () => {
    routeAs('ADMIN', () => ({ operatorEnabled: false }))
    render(<App />)

    expect(await screen.findByRole('heading', { name: 'Console page' })).toBeInTheDocument()
    expect(apiFetchMock.mock.calls.map((c) => c[0])).not.toContain('/exec/access?hostId=h1')
  })

  it('does not show not-allowed to an OPERATOR while the capabilities are loading', async () => {
    let resolve: (v: unknown) => void = () => {}
    const pending = new Promise((r) => (resolve = r))
    routeAs('OPERATOR', () => pending)
    render(<App />)

    await waitFor(() => expect(capabilityCalls()).toHaveLength(1))
    expect(screen.queryByText(/not allowed to view/i)).not.toBeInTheDocument()
    resolve({ operatorEnabled: true })
    expect(await screen.findByRole('heading', { name: 'Console page' })).toBeInTheDocument()
  })
})

describe('legacy stack URLs', () => {
  afterEach(() => window.history.pushState({}, '', '/'))

  it.each([
    ['/environments/h1/stacks', '/environments/h1/deployments'],
    ['/environments/h1/stacks/d9', '/environments/h1/deployments/d9'],
  ])('redirects %s to %s', async (from, to) => {
    window.history.pushState({}, '', from)
    route({
      'GET /auth/me': () => ({ username: 'admin', role: 'ADMIN', setupRequired: false }),
      'GET /hosts/overview': () => [],
      'GET /hosts': () => [],
      'GET /notifications/unread-count': () => ({ count: 0 }),
      'GET /hosts/h1/deployments': () => [],
      'GET /hosts/h1/managed-deployments': () => [],
      'GET /hosts/h1/managed-deployments/d9': () => new Promise(() => {}),
      'GET /hosts/h1/managed-deployments/d9/versions': () => new Promise(() => {}),
    })
    render(<App />)

    await waitFor(() => expect(window.location.pathname).toBe(to))
  })
})

describe('App setup gate', () => {
  it('refetches the current user and shows the setup step when a call answers 403 SETUP_REQUIRED', async () => {
    let setupPending = false
    route({
      'GET /auth/me': () =>
        setupPending
          ? { username: 'admin', role: 'ADMIN', setupRequired: false, setupStep: 'TWO_FACTOR' }
          : { username: 'admin', role: 'ADMIN', setupRequired: false },
      'GET /hosts/overview': () => {
        setupPending = true
        throw new ApiError(403, 'forbidden', 'SETUP_REQUIRED', undefined, undefined, undefined, undefined, '/hosts/overview')
      },
      'POST /auth/2fa/setup': () => ({ secret: 'JBSWY3DPEHPK3PXP', otpauthUri: 'otpauth://totp/x?secret=JBSWY3DPEHPK3PXP' }),
    })
    render(<App />)

    expect(await screen.findByText('JBSWY3DPEHPK3PXP')).toBeInTheDocument()
    expect(apiFetchMock.mock.calls.filter(([path]) => path === '/auth/me').length).toBeGreaterThanOrEqual(2)
  })

  it('does not refetch the current user for a SETUP_REQUIRED answer of an /auth call', async () => {
    route({
      'GET /auth/me': () => ({ username: 'admin', role: 'ADMIN', setupRequired: false }),
      'GET /hosts/overview': () => [],
    })
    render(<App />)
    await screen.findByRole('link', { name: 'Environments' })
    const before = apiFetchMock.mock.calls.filter(([path]) => path === '/auth/me').length

    await queryClient
      .fetchQuery({
        queryKey: ['x'],
        queryFn: () => Promise.reject(new ApiError(403, 'forbidden', 'SETUP_REQUIRED', undefined, undefined, undefined, undefined, '/auth/2fa/confirm')),
        retry: false,
      })
      .catch(() => undefined)
    await new Promise((r) => setTimeout(r, 50))

    expect(apiFetchMock.mock.calls.filter(([path]) => path === '/auth/me').length).toBe(before)
  })
})

describe('App session changed in another tab', () => {
  const blurAndFocus = () =>
    act(() => {
      focusManager.setFocused(false)
      focusManager.setFocused(true)
    })
  afterEach(() => focusManager.setFocused(undefined))

  it('shows the new user and drops the old user data when /auth/me answers another username on focus', async () => {
    let me = { username: 'alice', role: 'ADMIN', setupRequired: false }
    route({ 'GET /auth/me': () => me, 'GET /hosts/overview': () => [] })
    render(<App />)
    await screen.findByRole('link', { name: 'Environments' })
    expect(screen.getByText('alice')).toBeInTheDocument()
    queryClient.setQueryData(['ai', 'sessions'], [{ id: 'alices-chat' }])

    me = { username: 'bob', role: 'VIEWER', setupRequired: false }
    blurAndFocus()

    expect(await screen.findByText('bob')).toBeInTheDocument()
    expect(queryClient.getQueryData(['ai', 'sessions'])).toBeUndefined()
  })

  it('keeps the other queries while the same user is still signed in on focus', async () => {
    route({ 'GET /auth/me': () => ({ username: 'alice', role: 'ADMIN', setupRequired: false }), 'GET /hosts/overview': () => [] })
    render(<App />)
    await screen.findByRole('link', { name: 'Environments' })
    queryClient.setQueryData(['ai', 'sessions'], [{ id: 'alices-chat' }])
    const calls = () => apiFetchMock.mock.calls.filter(([path]) => path === '/auth/me').length
    const before = calls()

    blurAndFocus()
    await waitFor(() => expect(calls()).toBe(before + 1))

    expect(queryClient.getQueryData(['ai', 'sessions'])).toBeDefined()
  })

  it('shows the login page when the session was signed out in another tab', async () => {
    let signedIn = true
    route({
      'GET /auth/me': () => (signedIn ? { username: 'alice', role: 'ADMIN', setupRequired: false } : unauthorized()),
      'GET /hosts/overview': () => [],
    })
    render(<App />)
    await screen.findByRole('link', { name: 'Environments' })

    signedIn = false
    blurAndFocus()

    expect(await screen.findByLabelText('Username')).toBeInTheDocument()
  })
})

describe('App failed background refetch of the current user', () => {
  afterEach(() => focusManager.setFocused(undefined))

  it.each([
    ['a server error', () => new ApiError(500, 'boom')],
    ['a network error', () => new TypeError('Failed to fetch')],
  ])('keeps the signed-in app when the refetch on focus fails with %s', async (_, makeError) => {
    let failing = false
    route({
      'GET /auth/me': () => {
        if (failing) throw makeError()
        return { username: 'alice', role: 'ADMIN', setupRequired: false }
      },
      'GET /hosts/overview': () => [],
    })
    render(<App />)
    await screen.findByRole('link', { name: 'Environments' })
    const calls = () => apiFetchMock.mock.calls.filter(([path]) => path === '/auth/me').length
    const before = calls()

    failing = true
    act(() => {
      focusManager.setFocused(false)
      focusManager.setFocused(true)
    })
    await waitFor(() => expect(calls()).toBe(before + 1))
    await new Promise((r) => setTimeout(r, 50))

    expect(screen.getByRole('link', { name: 'Environments' })).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })
})

describe('App failed first load of the current user', () => {
  it.each([
    ['a server error', () => new ApiError(500, 'boom')],
    ['a network error', () => new TypeError('Failed to fetch')],
  ])('shows that the server cannot be reached after %s', async (_, makeError) => {
    route({
      'GET /auth/me': () => {
        throw makeError()
      },
    })
    render(<App />)

    expect(await screen.findByRole('alert')).toHaveTextContent('Could not reach the server')
    expect(screen.queryByRole('link', { name: 'Environments' })).not.toBeInTheDocument()
  })

  it('offers Try again on a 502 from the server', async () => {
    route({
      'GET /auth/me': () => {
        throw new ApiError(502, 'bad gateway')
      },
    })
    render(<App />)

    const retry = await screen.findByRole('button', { name: 'Try again' })
    expect(retry).toBeInTheDocument()
    // Only the text is announced; a retry must not re-announce the button.
    expect(screen.getByRole('alert')).not.toContainElement(retry)
  })

  it('shows the app after Try again reaches the server', async () => {
    let attempts = 0
    route({
      'GET /auth/me': () => {
        attempts += 1
        if (attempts === 1) throw new ApiError(502, 'bad gateway')
        return { username: 'admin', role: 'ADMIN', setupRequired: false }
      },
      'GET /hosts/overview': () => [],
    })
    render(<App />)

    fireEvent.click(await screen.findByRole('button', { name: 'Try again' }))

    expect(await screen.findByRole('link', { name: 'Environments' })).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(attempts).toBe(2)
  })
})

describe('App failed sign-out', () => {
  const me = { username: 'admin', role: 'ADMIN', setupRequired: false, locale: 'en' }

  async function signOut() {
    const trigger = await screen.findByRole('button', { name: /admin/ })
    trigger.focus()
    fireEvent.keyDown(trigger, { key: 'Enter' })
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Sign out' }))
  }

  it('tells the user they are still signed in and signs out on retry', async () => {
    let failing = true
    let loggedIn = true
    route({
      'GET /auth/me': () => (loggedIn ? me : unauthorized()),
      'GET /hosts/overview': () => [],
      'POST /auth/logout': () => {
        if (failing) throw new ApiError(500, 'boom')
        loggedIn = false
      },
    })
    render(<App />)
    await signOut()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Signing out failed. You are still signed in.')

    failing = false
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }))
    expect(await screen.findByLabelText('Username')).toBeInTheDocument()
  })

  it('treats a 401 from logout as signed out, without an alert', async () => {
    let loggedIn = true
    route({
      'GET /auth/me': () => (loggedIn ? me : unauthorized()),
      'GET /hosts/overview': () => [],
      'POST /auth/logout': () => {
        loggedIn = false
        throw new ApiError(401, 'unauthorized', undefined, undefined, undefined, undefined, undefined, '/auth/logout')
      },
    })
    render(<App />)
    await signOut()

    expect(await screen.findByLabelText('Username')).toBeInTheDocument()
    expect(screen.queryByText(/still signed in/)).not.toBeInTheDocument()
  })

  it('dismisses the alert', async () => {
    route({
      'GET /auth/me': () => me,
      'GET /hosts/overview': () => [],
      'POST /auth/logout': () => {
        throw new ApiError(403, 'forbidden')
      },
    })
    render(<App />)
    await signOut()
    await screen.findByRole('alert')

    fireEvent.click(screen.getByRole('button', { name: 'Dismiss' }))
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
  })
})
