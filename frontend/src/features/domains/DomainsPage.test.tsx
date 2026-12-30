import { focusManager, QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { ENV_RESOURCES } from '../hosts/resources.ts'
import { DomainsPage } from './DomainsPage.tsx'

const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))
vi.mock('../deployments/deploy-output/DeployOutput.tsx', () => ({
  DeployOutput: ({ runId, onFinished }: { runId: string; onFinished?: (r: 'DONE' | 'FAILED' | 'UNAVAILABLE') => void }) => (
    <div>
      <p>output of run {runId}</p>
      <button onClick={() => onFinished?.('DONE')}>finish run</button>
      <button onClick={() => onFinished?.('FAILED')}>fail run</button>
      <button onClick={() => onFinished?.('UNAVAILABLE')}>lose run</button>
    </div>
  ),
}))

afterEach(() => {
  localStorage.clear()
  cleanup()
  apiFetch.mockReset()
})

const instance = {
  type: 'TRAEFIK',
  acmeEmail: 'ops@example.com',
  defaultCertMode: 'ACME_HTTP',
  dnsProvider: null,
  dnsCredentialsHint: null,
  deploymentId: 'd1',
  deploymentStatus: 'RUNNING',
}

function mockApi(role: string, managed: unknown, post?: unknown) {
  apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
    if (path === '/auth/me') return Promise.resolve({ username: 'u', role, setupRequired: false })
    if (path === '/hosts/h1/proxy/managed' && options?.method === 'POST') {
      return post instanceof Error ? Promise.reject(post) : Promise.resolve(post)
    }
    if (path === '/hosts/h1/proxy/managed') return Promise.resolve(managed)
    if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
      if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
    return Promise.reject(new Error(`unexpected ${path}`))
  })
}

function renderPage(client = new QueryClient({ defaultOptions: { queries: { retry: false } } })) {
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={['/environments/h1/domains']}>
        <Routes>
          <Route path="/environments/:id/domains" element={<DomainsPage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

describe('DomainsPage', () => {
  it('registers Domains as an environment resource', () => {
    expect(ENV_RESOURCES.map((r) => r.slug)).toContain('domains')
  })

  it.each([
    [true, 1],
    [false, 0],
  ])('shows a pending redeploy only while one is due (%s)', async (redeployNeeded, count) => {
    mockApi('ADMIN', { instance: { ...instance, redeployNeeded }, setupBlockedReason: null })
    renderPage()
    await screen.findByRole('link', { name: 'Open proxy deployment' })
    expect(screen.queryAllByText(/deploy the proxy again/i)).toHaveLength(count)
  })

  it('explains an existing proxy in plain language and offers no setup form', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: 'EXISTING_PROXY' })
    renderPage()
    expect(await screen.findByText(/already runs a reverse proxy/i)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Open containers' })).toHaveAttribute('href', '/environments/h1/containers')
    expect(screen.queryByRole('button', { name: 'Set up proxy' })).not.toBeInTheDocument()
  })

  it('explains busy ports when port 80 or 443 is taken', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: 'PORTS_IN_USE' })
    renderPage()
    expect(await screen.findByText(/port 80 or 443/i)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Set up proxy' })).not.toBeInTheDocument()
  })

  it('shows the setup form to an admin with Traefik preselected', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: null })
    renderPage()
    expect(await screen.findByRole('radio', { name: /Traefik/ })).toBeChecked()
    expect(screen.getByRole('radio', { name: /Caddy/ })).not.toBeChecked()
    expect(screen.getByRole('radio', { name: /Automatic/ })).toBeChecked()
  })

  it('sends Traefik, e-mail and automatic certificates on submit and then shows the live output', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: null }, { instance, runId: 'run-7' })
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    expect(await screen.findByText('output of run run-7')).toBeInTheDocument()
    expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/proxy/managed', {
      method: 'POST',
      body: { type: 'TRAEFIK', acmeEmail: 'ops@example.com', defaultCertMode: 'ACME_HTTP' },
    })
  })

  it('sends Caddy when chosen and accepts a missing e-mail', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: null }, { instance: { ...instance, type: 'CADDY' }, runId: 'r' })
    renderPage()
    fireEvent.click(await screen.findByRole('radio', { name: /Caddy/ }))
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    await screen.findByText('output of run r')
    expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/proxy/managed', {
      method: 'POST',
      body: { type: 'CADDY', defaultCertMode: 'ACME_HTTP' },
    })
  })

  it('requires an e-mail for Traefik before calling the server', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: null })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Set up proxy' }))
    expect(await screen.findByText(/Enter an e-mail address/)).toBeInTheDocument()
    expect(apiFetch).not.toHaveBeenCalledWith('/hosts/h1/proxy/managed', expect.objectContaining({ method: 'POST' }))
  })

  it('tells the user certificates are uploaded in the next step when choosing their own', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: null })
    renderPage()
    fireEvent.click(await screen.findByRole('radio', { name: /own certificate/ }))
    expect(screen.getByText(/starts with automatic Let.s Encrypt certificates/i)).toBeInTheDocument()
  })

  it('shows a 409 PROXY_SETUP_BLOCKED error in plain language', async () => {
    mockApi(
      'ADMIN',
      { instance: null, setupBlockedReason: null },
      new ApiError(409, 'x', 'PROXY_SETUP_BLOCKED'),
    )
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/another proxy|port 80 or 443/i)
  })

  it('shows PROXY_EXISTS in plain language', async () => {
    mockApi('ADMIN', { instance: null, setupBlockedReason: null }, new ApiError(409, 'x', 'PROXY_EXISTS'))
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/already has a proxy/i)
  })

  it('switches to the state the server reported after a PROXY_EXISTS conflict', async () => {
    let conflict = false
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (options?.method === 'POST') {
        conflict = true
        return Promise.reject(new ApiError(409, 'x', 'PROXY_EXISTS'))
      }
      if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
      if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
      return Promise.resolve(conflict ? { instance, setupBlockedReason: null } : { instance: null, setupBlockedReason: null })
    })
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    expect(await screen.findByText(/No domains published yet/)).toBeInTheDocument()
  })

  it('shows a failure notice and the error badge when the setup run failed', async () => {
    let done = false
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (options?.method === 'POST') {
        done = true
        return Promise.resolve({ instance, runId: 'run-3' })
      }
      if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
      if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
      return Promise.resolve(done ? { instance: { ...instance, deploymentStatus: 'ERROR' }, setupBlockedReason: null } : { instance: null, setupBlockedReason: null })
    })
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    fireEvent.click(await screen.findByRole('button', { name: 'fail run' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/setup did not finish/i)
    expect(await screen.findByText('Error')).toBeInTheDocument()
  })

  it.each(['VIEWER', 'OPERATOR'])('shows %s a read-only explanation instead of the form', async (role) => {
    mockApi(role, { instance: null, setupBlockedReason: null })
    renderPage()
    expect(await screen.findByText(/Only administrators can set up/i)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Set up proxy' })).not.toBeInTheDocument()
    expect(screen.queryByRole('radio')).not.toBeInTheDocument()
  })

  it('does not claim a port or proxy conflict when the viewer cannot see the whole environment', async () => {
    mockApi('VIEWER', { instance: null, setupBlockedReason: 'UNKNOWN' })
    renderPage()
    expect(await screen.findByText(/Only administrators can set up/i)).toBeInTheDocument()
    // Real Blocked title from en/domains.json (DomainsPage.blockedTitle); it must not render for UNKNOWN.
    expect(screen.queryByText('A proxy is already in the way')).not.toBeInTheDocument()
  })

  it('shows the ready state with proxy type, status and an empty publish list', async () => {
    mockApi('VIEWER', { instance, setupBlockedReason: null })
    renderPage()
    expect(await screen.findByRole('heading', { name: 'Traefik' })).toBeInTheDocument()
    expect(screen.getByText('Running')).toBeInTheDocument()
    expect(await screen.findByText(/No domains published yet/)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Open proxy deployment' })).toHaveAttribute('href', '/environments/h1/deployments/d1')
  })

  it.each([
    ['ADMIN', true],
    ['OPERATOR', true],
    ['VIEWER', false],
  ])('offers publishing on the ready state for %s: %s', async (role, canPublish) => {
    mockApi(role, { instance, setupBlockedReason: null })
    renderPage()
    expect(await screen.findByText(/No domains published yet/)).toBeInTheDocument()
    expect(!!screen.queryByRole('button', { name: 'Publish a container' })).toBe(canPublish)
  })

  it.each([
    ['ADMIN', true],
    ['VIEWER', false],
  ])('shows the certificates section on the ready state for %s (upload button: %s)', async (role, canUpload) => {
    mockApi(role, { instance, setupBlockedReason: null })
    renderPage()
    expect(await screen.findByRole('heading', { name: 'Your certificates' })).toBeInTheDocument()
    expect(await screen.findByText('No certificates yet')).toBeInTheDocument()
    expect(!!screen.queryByRole('button', { name: 'Upload certificate' })).toBe(canUpload)
  })

  it('refreshes to the ready state after the setup run finishes', async () => {
    let done = false
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (options?.method === 'POST') {
        done = true
        return Promise.resolve({ instance, runId: 'run-9' })
      }
      if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
      if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
      return Promise.resolve(done ? { instance, setupBlockedReason: null } : { instance: null, setupBlockedReason: null })
    })
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    fireEvent.click(await screen.findByRole('button', { name: 'finish run' }))
    await waitFor(() => expect(screen.getByText(/No domains published yet/)).toBeInTheDocument())
  })

  it.each([
    ['the proxy state', instance],
    ['the setup form', null],
  ])('shows %s again when the setup run output is lost', async (_name, after) => {
    let posted = false
    let lost = false
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (options?.method === 'POST') {
        posted = true
        return Promise.resolve({ instance, runId: 'run-9' })
      }
      if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
      if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
      return Promise.resolve({ instance: posted && lost ? after : null, setupBlockedReason: null })
    })
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    const lose = await screen.findByRole('button', { name: 'lose run' })
    expect(screen.queryByRole('button', { name: 'Set up proxy' })).not.toBeInTheDocument()
    const reads = () => apiFetch.mock.calls.filter(([p, o]) => p === '/hosts/h1/proxy/managed' && !o?.method).length
    const before = reads()
    lost = true
    fireEvent.click(lose)
    await waitFor(() => expect(reads()).toBeGreaterThan(before))
    if (after) expect(await screen.findByRole('link', { name: 'Open proxy deployment' })).toBeInTheDocument()
    else expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
    expect(screen.queryByText(/setup did not finish/i)).not.toBeInTheDocument()
  })

  describe('while the state is re-read after the setup run ended', () => {
    /** Loses the run output and holds back the re-read that follows until the test settles it. */
    async function loseRunWithPendingReread() {
      let resolve!: (value: unknown) => void
      let reject!: (error: Error) => void
      const reread = new Promise((res, rej) => {
        resolve = res
        reject = rej
      })
      let ended = false
      apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
        if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
        if (options?.method === 'POST') return Promise.resolve({ instance, runId: 'run-9' })
        if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
        if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
        return ended ? reread : Promise.resolve({ instance: null, setupBlockedReason: null })
      })
      renderPage()
      fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
      fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
      const lose = await screen.findByRole('button', { name: 'lose run' })
      ended = true
      await act(async () => {
        fireEvent.click(lose)
      })
      return { resolve, reject }
    }

    const setupForm = () => screen.queryByRole('button', { name: 'Set up proxy' })

    it('never shows the setup form when the proxy turns out to exist', async () => {
      const { resolve } = await loseRunWithPendingReread()
      expect(setupForm()).not.toBeInTheDocument()
      await act(async () => resolve({ instance, setupBlockedReason: null }))
      expect(await screen.findByRole('link', { name: 'Open proxy deployment' })).toBeInTheDocument()
      expect(setupForm()).not.toBeInTheDocument()
    })

    it('shows the setup form once the re-read confirms there is no proxy', async () => {
      const { resolve } = await loseRunWithPendingReread()
      expect(setupForm()).not.toBeInTheDocument()
      await act(async () => resolve({ instance: null, setupBlockedReason: null }))
      expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
    })

    it('offers a retry instead of the setup form when the re-read fails', async () => {
      const { reject } = await loseRunWithPendingReread()
      await act(async () => reject(new ApiError(500, 'boom')))
      expect(await screen.findByRole('button', { name: 'Retry' })).toBeInTheDocument()
      expect(screen.getByRole('alert')).toHaveTextContent(/Could not load/)
      expect(setupForm()).not.toBeInTheDocument()
    })
  })

  it('does not hide the proxy state behind the output while the setup run is still going', async () => {
    let posted = false
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (options?.method === 'POST') {
        posted = true
        return Promise.resolve({ instance, runId: 'run-9' })
      }
      if (path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
      if (path === '/hosts/h1/proxy/routes' || path === '/hosts/h1/proxy/routes/status') return Promise.resolve([])
      return Promise.resolve({ instance: posted ? instance : null, setupBlockedReason: null })
    })
    renderPage()
    fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
    fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
    await screen.findByText('output of run run-9')
    act(() => {
      focusManager.setFocused(false)
      focusManager.setFocused(true)
    })
    expect(await screen.findByRole('link', { name: 'Open proxy deployment' })).toBeInTheDocument()
    expect(screen.getByText('output of run run-9')).toBeInTheDocument()
    focusManager.setFocused(undefined)
  })

  it('shows a retryable error when the proxy state cannot be loaded', async () => {
    apiFetch.mockImplementation((path: string) =>
      path === '/auth/me'
        ? Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
        : Promise.reject(new ApiError(500, 'boom')),
    )
    renderPage()
    expect(await screen.findByRole('alert')).toHaveTextContent(/Could not load/)
    expect(screen.getByRole('button', { name: 'Retry' })).toBeInTheDocument()
  })

  describe('removing the proxy', () => {
    const route = { id: 'r1', hostname: 'app.example.com', aliases: ['www.example.com'], containerName: 'web', targetPort: 80, backendScheme: 'HTTP', pathPrefix: null, entrypoint: null, certMode: 'ACME_HTTP', certificateId: null, redirectHttps: true, basicAuthUsers: [], responseHeaders: {}, advancedActive: false, containerState: 'running', detached: false }

    /** Serves a proxy that disappears once DELETE (or appears once POST) succeeds. */
    function mockRemovable(role: string, options: { current?: unknown; failWith?: Error; reread?: () => Promise<unknown> } = {}) {
      let current: unknown = 'current' in options ? options.current : instance
      let removed = false
      apiFetch.mockImplementation((path: string, init?: { method?: string }) => {
        if (path === '/auth/me') return Promise.resolve({ username: 'u', role, setupRequired: false })
        if (init?.method === 'DELETE') {
          if (options.failWith) return Promise.reject(options.failWith)
          current = null
          removed = true
          return Promise.resolve(undefined)
        }
        if (init?.method === 'POST') {
          current = instance
          return Promise.resolve({ instance, runId: 'run-5' })
        }
        if (path === '/hosts/h1/proxy/managed') {
          return removed && options.reread ? options.reread() : Promise.resolve({ instance: current, setupBlockedReason: null })
        }
        if (path === '/hosts/h1/proxy/routes') return Promise.resolve([route])
        if (path === '/hosts/h1/proxy/routes/status' || path === '/hosts/h1/proxy/certificates') return Promise.resolve([])
        return Promise.reject(new Error(`unexpected ${path}`))
      })
    }
    const deleteCall = ['/hosts/h1/proxy/managed', { method: 'DELETE' }] as const

    it('asks an admin to confirm, naming the affected domains, and then shows the setup card again', async () => {
      mockRemovable('ADMIN')
      renderPage()
      fireEvent.click(await screen.findByRole('button', { name: 'Remove proxy' }))
      const dialog = await screen.findByRole('dialog', { name: 'Remove the reverse proxy?' })
      await waitFor(() => expect(within(dialog).getByText('app.example.com')).toBeInTheDocument())
      expect(within(dialog).getByText('www.example.com')).toBeInTheDocument()
      expect(dialog).toHaveTextContent(/containers keep running/i)
      expect(dialog).toHaveTextContent(/custom proxy configuration/i)
      expect(dialog).toHaveTextContent(/certificates you uploaded stay/i)
      expect(apiFetch).not.toHaveBeenCalledWith(...deleteCall)

      fireEvent.click(within(dialog).getByRole('button', { name: 'Remove proxy' }))

      expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
      expect(apiFetch).toHaveBeenCalledWith(...deleteCall)
    })

    async function confirmRemoval() {
      fireEvent.click(await screen.findByRole('button', { name: 'Remove proxy' }))
      fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Remove proxy' }))
    }

    it('closes the dialog and drops the removed proxy when reading the state again fails', async () => {
      const reread = vi.fn().mockRejectedValue(new ApiError(502, 'x'))
      mockRemovable('ADMIN', { reread })
      renderPage()

      await confirmRemoval()

      expect(await screen.findByRole('alert')).toHaveTextContent(/could not load the domain settings/i)
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
      expect(screen.queryByRole('heading', { name: 'Traefik' })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: 'Set up proxy' })).not.toBeInTheDocument()

      reread.mockResolvedValue({ instance: null, setupBlockedReason: null })
      fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
      expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
    })

    it('shows neither the removed proxy nor a setup form while the state is read again', async () => {
      let answer: (value: unknown) => void = () => {}
      mockRemovable('ADMIN', { reread: () => new Promise((resolve) => (answer = resolve)) })
      renderPage()

      await confirmRemoval()

      expect(await screen.findByRole('status', { name: 'Loading domains' })).toBeInTheDocument()
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
      expect(screen.queryByRole('heading', { name: 'Traefik' })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: 'Set up proxy' })).not.toBeInTheDocument()

      await act(async () => answer({ instance: null, setupBlockedReason: 'PORTS_IN_USE' }))
      expect(await screen.findByText(/already used by a container/i)).toBeInTheDocument()
    })

    it('does nothing when the confirmation is cancelled', async () => {
      mockRemovable('ADMIN')
      renderPage()
      fireEvent.click(await screen.findByRole('button', { name: 'Remove proxy' }))
      fireEvent.click(await screen.findByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
      expect(apiFetch).not.toHaveBeenCalledWith(...deleteCall)
    })

    it('offers removal when the proxy deployment is missing', async () => {
      mockRemovable('ADMIN', { current: { ...instance, deploymentId: null, deploymentStatus: null } })
      renderPage()
      expect(await screen.findByText('Deployment missing')).toBeInTheDocument()
      expect(screen.getByText(/remove the proxy, then set it up again/i)).toBeInTheDocument()
      fireEvent.click(screen.getByRole('button', { name: 'Remove proxy' }))
      const dialog = await screen.findByRole('dialog')
      expect(dialog).toHaveTextContent(/deployment is already gone/i)
      fireEvent.click(within(dialog).getByRole('button', { name: 'Remove proxy' }))
      expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
    })

    it.each(['OPERATOR', 'VIEWER'])('does not offer removal to %s', async (role) => {
      mockRemovable(role, { current: { ...instance, deploymentStatus: null } })
      renderPage()
      expect(await screen.findByText('Deployment missing')).toBeInTheDocument()
      expect(screen.getByText(/ask an administrator/i)).toBeInTheDocument()
      expect(screen.queryByRole('button', { name: 'Remove proxy' })).not.toBeInTheDocument()
    })

    it.each([
      [new ApiError(502, 'x', 'COMPOSE_DOWN_FAILED'), /could not stop the proxy/i],
      [new ApiError(409, 'x', 'DEPLOYMENT_IN_PROGRESS'), /being deployed/i],
      [new ApiError(403, 'x'), /only administrators/i],
      [new ApiError(500, 'x'), /could not be removed/i],
      [new ApiError(409, 'x', 'DEPLOYMENT_FILES_NOT_REMOVED'), /stopped but not removed.*ask an admin to check the permissions.*on the server/i],
    ])('keeps the dialog open and explains a failed removal (%#)', async (failWith, message) => {
      mockRemovable('ADMIN', { failWith })
      renderPage()
      fireEvent.click(await screen.findByRole('button', { name: 'Remove proxy' }))
      const dialog = await screen.findByRole('dialog')
      fireEvent.click(within(dialog).getByRole('button', { name: 'Remove proxy' }))
      expect(await within(dialog).findByRole('alert')).toHaveTextContent(message)
    })

    it('leaves the finished setup run behind after removing the freshly set up proxy', async () => {
      mockRemovable('ADMIN', { current: null })
      renderPage()
      fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
      fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
      fireEvent.click(await screen.findByRole('button', { name: 'finish run' }))
      fireEvent.click(await screen.findByRole('button', { name: 'Remove proxy' }))
      fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Remove proxy' }))
      expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
      expect(screen.queryByText('output of run run-5')).not.toBeInTheDocument()
    })
  })

  describe('advanced mode', () => {
    it('offers the switch once a proxy exists and reveals the proxy settings to admins only', async () => {
      mockApi('ADMIN', { instance, setupBlockedReason: null })
      renderPage()
      const toggle = await screen.findByRole('switch', { name: 'Advanced mode' })
      expect(toggle).not.toBeChecked()
      expect(screen.queryByRole('heading', { name: 'Proxy settings' })).not.toBeInTheDocument()
      fireEvent.click(toggle)
      expect(await screen.findByRole('heading', { name: 'Proxy settings' })).toBeInTheDocument()
      fireEvent.click(screen.getByRole('switch', { name: 'Advanced mode' }))
      await waitFor(() => expect(screen.queryByRole('heading', { name: 'Proxy settings' })).not.toBeInTheDocument())
      // the always visible Certificates section is not part of the toggle
      expect(screen.getByRole('heading', { name: 'Your certificates' })).toBeInTheDocument()
    })

    it('remembers the choice after a reload', async () => {
      mockApi('ADMIN', { instance, setupBlockedReason: null })
      renderPage()
      fireEvent.click(await screen.findByRole('switch', { name: 'Advanced mode' }))
      cleanup()
      renderPage()
      await waitFor(() => expect(screen.getByRole('switch', { name: 'Advanced mode' })).toBeChecked())
    })

    it('does not show the proxy settings to an operator', async () => {
      mockApi('OPERATOR', { instance, setupBlockedReason: null })
      renderPage()
      fireEvent.click(await screen.findByRole('switch', { name: 'Advanced mode' }))
      await screen.findByText(/No domains published yet/)
      expect(screen.queryByRole('heading', { name: 'Proxy settings' })).not.toBeInTheDocument()
    })

    it('has no switch before a proxy is set up', async () => {
      mockApi('ADMIN', { instance: null, setupBlockedReason: null })
      renderPage()
      await screen.findByText('Set up the reverse proxy')
      expect(screen.queryByRole('switch', { name: 'Advanced mode' })).not.toBeInTheDocument()
    })
  })

  describe('switching the environment', () => {
    /** Serves two environments and renders a link to each next to the page, as the environment switcher would. */
    function renderTwo(proxies: Record<string, unknown>) {
      apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
        if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
        if (options?.method === 'POST') return Promise.resolve({ instance, runId: 'run-h1' })
        const [, host, rest] = /^\/hosts\/(h\d)\/proxy\/(.+)$/.exec(path) ?? []
        if (rest === 'managed') return Promise.resolve({ instance: proxies[host], setupBlockedReason: null })
        if (rest === 'certificates' || rest === 'routes' || rest === 'routes/status') return Promise.resolve([])
        return Promise.reject(new Error(`unexpected ${path}`))
      })
      render(
        <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
          <MemoryRouter initialEntries={['/environments/h1/domains']}>
            <Link to="/environments/h1/domains">env one</Link>
            <Link to="/environments/h2/domains">env two</Link>
            <Routes>
              <Route path="/environments/:id/domains" element={<DomainsPage />} />
            </Routes>
          </MemoryRouter>
        </QueryClientProvider>,
      )
    }

    it('drops the setup run of the previous environment and shows the new setup card', async () => {
      renderTwo({ h1: null, h2: null })
      fireEvent.change(await screen.findByLabelText('E-mail for Let’s Encrypt'), { target: { value: 'ops@example.com' } })
      fireEvent.click(screen.getByRole('button', { name: 'Set up proxy' }))
      expect(await screen.findByText('output of run run-h1')).toBeInTheDocument()

      fireEvent.click(screen.getByRole('link', { name: 'env two' }))

      expect(await screen.findByRole('button', { name: 'Set up proxy' })).toBeInTheDocument()
      expect(screen.queryByText('output of run run-h1')).not.toBeInTheDocument()
      expect(screen.getByLabelText('E-mail for Let’s Encrypt')).toHaveValue('')
    })

    it('empties typed certificate mode, DNS provider and credentials when both proxies are cached', async () => {
      localStorage.setItem('shipir.domains.advanced.u', '1')
      renderTwo({ h1: instance, h2: instance })
      await screen.findByRole('heading', { name: 'Proxy settings' })
      fireEvent.click(screen.getByRole('link', { name: 'env two' }))
      await screen.findByRole('heading', { name: 'Proxy settings' })
      fireEvent.click(screen.getByRole('link', { name: 'env one' }))

      fireEvent.change(await screen.findByLabelText('Default certificate'), { target: { value: 'INTERNAL' } })
      fireEvent.change(screen.getByLabelText('DNS provider'), { target: { value: 'cloudflare' } })
      fireEvent.change(screen.getByLabelText('Variable name'), { target: { value: 'CF_DNS_API_TOKEN' } })
      fireEvent.change(screen.getByLabelText('Variable value'), { target: { value: 'secret-of-h1' } })

      fireEvent.click(screen.getByRole('link', { name: 'env two' }))

      expect(screen.getByLabelText('Default certificate')).toHaveValue('ACME_HTTP')
      expect(screen.getByLabelText('DNS provider')).toHaveValue('')
      expect(screen.getByLabelText('Variable name')).toHaveValue('')
      expect(screen.getByLabelText('Variable value')).toHaveValue('')
    })
  })
})

describe('DomainsPage after a failed background refetch', () => {
  let failure: ApiError | null = null

  async function setup() {
    failure = null
    mockApi('ADMIN', { instance: null, setupBlockedReason: null })
    const serve = apiFetch.getMockImplementation()!
    apiFetch.mockImplementation((path: string, options?: { method?: string }) =>
      path === '/hosts/h1/proxy/managed' && failure ? Promise.reject(failure) : serve(path, options),
    )
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    renderPage(client)
    const email = await screen.findByLabelText(/e-mail for let/i)
    fireEvent.change(email, { target: { value: 'typed@example.com' } })
    return { email, refetch: () => act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] })) }
  }

  it('keeps the typed setup input and shows a notice that Retry clears', async () => {
    const { email, refetch } = await setup()
    failure = new ApiError(502, 'bad gateway')
    await refetch()
    expect(await screen.findByText(/could not refresh/i)).toBeInTheDocument()
    expect(screen.getByLabelText(/e-mail for let/i)).toBe(email)
    expect(email).toHaveValue('typed@example.com')

    failure = null
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    await waitFor(() => expect(screen.queryByText(/could not refresh/i)).not.toBeInTheDocument())
    expect(email).toBeInTheDocument()
    expect(email).toHaveValue('typed@example.com')
  })

  it('replaces the content when the refetch answers 403', async () => {
    const { refetch } = await setup()
    failure = new ApiError(403, 'Access denied', 'FORBIDDEN')
    await refetch()
    await waitFor(() => expect(screen.queryByLabelText(/e-mail for let/i)).not.toBeInTheDocument())
    expect(screen.getByRole('button', { name: 'Retry' })).toBeInTheDocument()
  })

  it('shows the error screen when the first load fails', async () => {
    mockApi('ADMIN', null)
    const serve = apiFetch.getMockImplementation()!
    apiFetch.mockImplementation((path: string) =>
      path === '/hosts/h1/proxy/managed' ? Promise.reject(new ApiError(502, 'bad gateway')) : serve(path),
    )
    renderPage()
    expect(await screen.findByRole('button', { name: 'Retry' })).toBeInTheDocument()
    expect(screen.queryByText(/could not refresh/i)).not.toBeInTheDocument()
  })
})
