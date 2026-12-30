import { QueryClient, QueryClientProvider, focusManager } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { describeScanError } from './api.ts'
import { VulnerabilitiesPage } from './VulnerabilitiesPage.tsx'

const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

afterEach(() => {
  vi.useRealTimers()
  focusManager.setFocused(undefined)
  cleanup()
  apiFetch.mockReset()
})

const counts = { critical: 0, high: 0, medium: 0, low: 0, unknown: 0 }
const finding = (over: Record<string, unknown> = {}) => ({
  cveId: 'CVE-2024-0001',
  severity: 'HIGH',
  packageName: 'openssl',
  installedVersion: '3.0.1',
  fixedVersion: '3.0.9',
  primaryUrl: 'https://avd.example/CVE-2024-0001',
  title: 'Buffer overflow',
  hint: { kind: 'FIX_AVAILABLE', text: 'Upgrade openssl to 3.0.9 by rebuilding or upgrading the base image.' },
  ...over,
})
const container = (over: Record<string, unknown> = {}) => ({
  containerId: 'c1',
  name: 'web',
  image: 'nginx:1.25',
  imageId: 'sha256:aaa',
  deploymentId: 'd1',
  deploymentName: 'shop',
  status: 'OK',
  errorCode: null,
  scannedAt: '2026-12-01T10:00:00Z',
  dbVersion: '2026-12-01',
  truncated: false,
  stale: false,
  counts: { ...counts, high: 1 },
  findings: [finding()],
  ...over,
})
const report = (containers: unknown[], scanEnabled = true, scanRunning = false) => ({ hostId: 'h1', scanEnabled, scanRunning, containers })

interface Setup {
  role?: string
  canOperate?: boolean
  report: unknown
  scan?: () => Promise<unknown>
}
function mockApi({ role = 'ADMIN', canOperate = true, report: body, scan }: Setup) {
  apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
    if (path === '/auth/me') return Promise.resolve({ username: 'u', role, setupRequired: false })
    if (path === '/hosts') return Promise.resolve([{ id: 'h1', name: 'Local', connectionType: 'LOCAL', tags: [], canOperate }])
    if (path === '/hosts/h1/vulnerabilities/scan' && options?.method === 'POST') return scan ? scan() : Promise.resolve(undefined)
    if (path === '/hosts/h1/vulnerabilities') return Promise.resolve(body)
    return Promise.reject(new Error(`unexpected ${path}`))
  })
}

function renderPage(url = '/environments/h1/vulnerabilities', switchTo?: string) {
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[url]}>
        {switchTo && <Link to={switchTo}>switch</Link>}
        <Routes>
          <Route path="/environments/:id/vulnerabilities" element={<VulnerabilitiesPage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

async function expandFirst() {
  fireEvent.click(await screen.findByRole('button', { name: /Show findings for web/ }))
}

describe('VulnerabilitiesPage', () => {
  it('shows a CVE with package, installed and fixed version and a link to the advisory', async () => {
    mockApi({ report: report([container()]) })
    renderPage()
    await expandFirst()
    const link = screen.getByRole('link', { name: 'CVE-2024-0001' })
    expect(link).toHaveAttribute('href', 'https://avd.example/CVE-2024-0001')
    expect(screen.getByText('openssl')).toBeInTheDocument()
    expect(screen.getByText('3.0.1')).toBeInTheDocument()
    expect(screen.getByText('3.0.9', { selector: 'td *, td' })).toBeInTheDocument()
    expect(screen.getByText('High', { selector: 'td *, td' })).toBeInTheDocument()
  })

  it('says a newer image is available and links to the deployment', async () => {
    mockApi({
      report: report([container({ findings: [finding({ hint: { kind: 'NEWER_IMAGE_AVAILABLE', text: 'x' } })] })]),
    })
    renderPage()
    await expandFirst()
    expect(screen.getByText(/A newer image is available/)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Go to deployment' })).toHaveAttribute('href', '/environments/h1/deployments/d1')
  })

  it('says which package version fixes it for a fix-available hint', async () => {
    mockApi({ report: report([container()]) })
    renderPage()
    await expandFirst()
    expect(screen.getByText('Fixed in openssl 3.0.9: rebuild or upgrade the base image.')).toBeInTheDocument()
  })

  it('says no fix is available yet and shows no fixed version', async () => {
    mockApi({
      report: report([container({ findings: [finding({ fixedVersion: null, hint: { kind: 'NO_FIX_YET', text: 'x' } })] })]),
    })
    renderPage()
    await expandFirst()
    expect(screen.getByText('No fix available yet.')).toBeInTheDocument()
  })

  it('shows a failed scan as failed, not as clean', async () => {
    mockApi({
      report: report([container({ status: 'FAILED', errorCode: 'SCAN_TIMEOUT', counts, findings: [], scannedAt: null })]),
    })
    renderPage()
    expect(await screen.findByText('Scan failed')).toBeInTheDocument()
    expect(screen.queryByText(/no (known )?vulnerabilities/i)).not.toBeInTheDocument()
  })

  it('tells that a failed scan shows the findings of the last good scan', async () => {
    mockApi({ report: report([container({ status: 'FAILED', errorCode: 'SCAN_TIMEOUT', stale: true })]) })
    renderPage()
    expect(await screen.findByText('Scan failed')).toBeInTheDocument()
    expect(screen.getByText(/last successful scan/)).toBeInTheDocument()
  })

  it('shows a container that was never scanned as not scanned', async () => {
    mockApi({
      report: report([container({ status: 'NOT_SCANNED', counts, findings: [], scannedAt: null, dbVersion: null })]),
    })
    renderPage()
    expect(await screen.findByText('Not scanned yet')).toBeInTheDocument()
    expect(screen.queryByText(/no (known )?vulnerabilities/i)).not.toBeInTheDocument()
  })

  it('shows a clean scan as having no known vulnerabilities', async () => {
    mockApi({ report: report([container({ counts, findings: [] })]) })
    renderPage()
    expect(await screen.findByText('No known vulnerabilities')).toBeInTheDocument()
  })

  it('explains that an administrator can enable scanning when it is disabled', async () => {
    mockApi({ role: 'VIEWER', report: report([], false) })
    renderPage()
    expect(await screen.findByText(/An administrator can enable scanning for this environment/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Scan now' })).not.toBeInTheDocument()
  })

  it('hides Scan now for a role without write access', async () => {
    mockApi({ role: 'VIEWER', report: report([container()]) })
    renderPage()
    await screen.findByText('web')
    expect(screen.queryByRole('button', { name: 'Scan now' })).not.toBeInTheDocument()
  })

  it('hides Scan now for an operator with only a view grant on the host', async () => {
    mockApi({ role: 'OPERATOR', canOperate: false, report: report([container()]) })
    renderPage()
    await screen.findByText('web')
    expect(screen.queryByRole('button', { name: 'Scan now' })).not.toBeInTheDocument()
  })

  it('shows Scan now for an operator with OPERATE on the host and reports the scan as started', async () => {
    mockApi({ role: 'OPERATOR', report: report([container()]) })
    const base = apiFetch.getMockImplementation()!
    let running = false
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (options?.method === 'POST') running = true
      if (path === '/hosts/h1/vulnerabilities') return Promise.resolve(report([container()], true, running))
      return base(path, options)
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText(/A scan is running\./)).toBeInTheDocument()
    expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/vulnerabilities/scan', { method: 'POST' })
  })

  it('shows the button as busy while the request is pending', async () => {
    let resolve!: () => void
    mockApi({ report: report([container()]), scan: () => new Promise<void>((r) => (resolve = r)) })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    await waitFor(() => expect(screen.getByRole('button', { name: 'Scan now' })).toHaveAttribute('aria-busy', 'true'))
    resolve()
    await waitFor(() => expect(screen.getByRole('button', { name: 'Scan now' })).not.toHaveAttribute('aria-busy'))
  })

  it('explains that a scan is already running on 409 SCAN_RUNNING', async () => {
    mockApi({
      report: report([container()]),
      scan: () => Promise.reject(new ApiError(409, 'conflict', 'SCAN_RUNNING')),
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText('A scan is already running for this environment.')).toBeInTheDocument()
  })

  it('names the wait from Retry-After on 429 SCAN_COOLDOWN', async () => {
    mockApi({
      report: report([container()]),
      scan: () => Promise.reject(new ApiError(429, 'too many', 'SCAN_COOLDOWN', undefined, undefined, 180)),
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText('A scan ran recently. You can scan again in 3 minutes.')).toBeInTheDocument()
  })

  it('says a scan ran recently on 429 SCAN_COOLDOWN without a Retry-After', async () => {
    mockApi({
      report: report([container()]),
      scan: () => Promise.reject(new ApiError(429, 'too many', 'SCAN_COOLDOWN')),
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText('A scan ran recently. Try again in a few minutes.')).toBeInTheDocument()
  })

  it('explains that scanning is turned off on 409 SCAN_DISABLED', async () => {
    mockApi({
      report: report([container()]),
      scan: () => Promise.reject(new ApiError(409, 'conflict', 'SCAN_DISABLED')),
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText('Scanning is turned off for this environment.')).toBeInTheDocument()
  })

  it('renders a CVE title with markup as literal text', async () => {
    mockApi({ report: report([container({ findings: [finding({ title: '<script>alert(1)</script>' })] })]) })
    renderPage()
    await expandFirst()
    expect(screen.getByText('<script>alert(1)</script>')).toBeInTheDocument()
    expect(document.body.querySelector('script')).toBeNull()
  })

  it('does not link an advisory URL that is not http(s)', async () => {
    mockApi({ report: report([container({ findings: [finding({ primaryUrl: 'javascript:alert(1)' })] })]) })
    renderPage()
    await expandFirst()
    expect(screen.queryByRole('link', { name: 'CVE-2024-0001' })).not.toBeInTheDocument()
    expect(screen.getByText('CVE-2024-0001')).toBeInTheDocument()
  })

  it('lists the severity counts of a container', async () => {
    mockApi({ report: report([container({ counts: { ...counts, critical: 2, high: 1 } })]) })
    renderPage()
    const row = (await screen.findByText('web')).closest('li')!
    expect(within(row).getByText('2 Critical')).toBeInTheDocument()
    expect(within(row).getByText('1 High')).toBeInTheDocument()
  })

  it('tells an administrator that a foreign trivy cache volume blocks scanning', async () => {
    mockApi({ report: report([container({ status: 'FAILED', errorCode: 'CACHE_VOLUME_NOT_OWNED', counts, findings: [], scannedAt: null })]) })
    renderPage()
    expect(await screen.findByText(/volume named shipir-trivy-cache that Shipir did not create blocks scanning/)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Open volumes' })).toHaveAttribute('href', '/environments/h1/volumes')
    const details = screen.getByText('Technical details').closest('details')!
    expect(details).not.toHaveAttribute('open')
    expect(within(details).getByText('CACHE_VOLUME_NOT_OWNED')).toBeInTheDocument()
  })

  it('names the vulnerability database', async () => {
    mockApi({ report: report([container()]) })
    renderPage()
    expect(await screen.findByText(/Vulnerability database 2026-12-01/)).toBeInTheDocument()
  })

  it('links the expand button to a panel that always exists', async () => {
    mockApi({ report: report([container()]) })
    renderPage()
    const toggle = await screen.findByRole('button', { name: /Show findings for web/ })
    const panel = document.getElementById(toggle.getAttribute('aria-controls')!)
    expect(panel).not.toBeNull()
    expect(panel).toHaveAttribute('hidden')
    fireEvent.click(toggle)
    expect(panel).not.toHaveAttribute('hidden')
  })

  it('shows the 403 text when Scan now is refused', async () => {
    mockApi({ report: report([container()]), scan: () => Promise.reject(new ApiError(403, 'forbidden')) })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText('You are not allowed to start a scan for this environment.')).toBeInTheDocument()
  })

  it('shows a no-access message with Retry when the report is forbidden', async () => {
    let fail = true
    apiFetch.mockImplementation((path: string) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'VIEWER', setupRequired: false })
      if (path === '/hosts') return Promise.resolve([])
      if (fail) return Promise.reject(new ApiError(403, 'forbidden'))
      return Promise.resolve(report([container()]))
    })
    renderPage()
    expect(await screen.findByText('You do not have access to the vulnerabilities of this environment.')).toBeInTheDocument()
    fail = false
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    expect(await screen.findByText('web')).toBeInTheDocument()
  })

  it('shows the unreachable-environment text for a 502 and a generic text otherwise', async () => {
    mockApi({ report: report([]) })
    apiFetch.mockImplementation((path: string) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'VIEWER', setupRequired: false })
      if (path === '/hosts') return Promise.resolve([])
      return Promise.reject(new ApiError(502, 'bad gateway', 'UNREACHABLE'))
    })
    renderPage()
    expect(await screen.findByText(/Could not reach the Docker/)).toBeInTheDocument()
    cleanup()
    apiFetch.mockImplementation((path: string) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'VIEWER', setupRequired: false })
      if (path === '/hosts') return Promise.resolve([])
      return Promise.reject(new ApiError(500, 'boom'))
    })
    renderPage()
    expect(await screen.findByText('Could not load the vulnerability report.')).toBeInTheDocument()
  })
})

describe('describeScanError', () => {
  const t = (key: string) => key
  it('maps every known code to its own explanation', () => {
    for (const code of ['CACHE_VOLUME_NOT_OWNED', 'SCAN_TIMEOUT', 'SCAN_EXIT_CODE', 'REPORT_UNPARSEABLE', 'REPORT_TRUNCATED', 'HOST_CREDENTIALS_UNAVAILABLE', 'UNREACHABLE']) {
      expect(describeScanError(code, t)).toBe(`VulnerabilitiesPage.scanError.${code}`)
    }
  })
  it('falls back for an unknown or missing code', () => {
    expect(describeScanError('SOMETHING_NEW', t)).toBe('VulnerabilitiesPage.scanError.unknown')
    expect(describeScanError(null, t)).toBe('VulnerabilitiesPage.scanError.unknown')
  })
})

describe('VulnerabilitiesPage while a scan runs', () => {
  const RUNNING = 'A scan is running. The results appear here as they come in.'
  const FINISHED = 'The scan has finished.'
  const tick = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms) })
  const reportCalls = (host = 'h1') => apiFetch.mock.calls.filter(([p]) => p === `/hosts/${host}/vulnerabilities`).length
  const two = (first: string, second: string, running: boolean) =>
    report(
      [container({ scannedAt: first }), container({ containerId: 'c2', name: 'api', imageId: 'sha256:bbb', scannedAt: second })],
      true,
      running,
    )
  const OLD = '2026-12-01T10:00:00Z'
  const NEW = '2026-12-02T10:00:00Z'

  /** The report answer can be changed or made to fail while the page is open. */
  function mockServer(initial: unknown) {
    const server = {
      report: initial,
      fail: undefined as Error | undefined,
      scan: () => Promise.resolve(undefined) as Promise<unknown>,
    }
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (path === '/hosts')
        return Promise.resolve(['h1', 'h2'].map((id) => ({ id, name: id, connectionType: 'LOCAL', tags: [], canOperate: true })))
      if (options?.method === 'POST') return server.scan()
      if (path === '/hosts/h2/vulnerabilities') return Promise.resolve(report([container({ name: 'other' })]))
      return server.fail ? Promise.reject(server.fail) : Promise.resolve(server.report)
    })
    return server
  }

  it('keeps polling after the first result and stops when the report says the scan ended', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(two(OLD, OLD, false))
    server.scan = () => {
      server.report = two(OLD, OLD, true)
      return Promise.resolve(undefined)
    }
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText(RUNNING)).toBeInTheDocument()

    server.report = two(NEW, OLD, true)
    await tick(5_000)
    const afterFirst = reportCalls()
    await tick(5_000)
    expect(reportCalls()).toBeGreaterThan(afterFirst)
    expect(screen.getByText(RUNNING)).toBeInTheDocument()

    server.report = two(NEW, NEW, false)
    await tick(5_000)
    expect(await screen.findByText(FINISHED)).toBeInTheDocument()
    expect(screen.queryByText(RUNNING)).not.toBeInTheDocument()
    const settled = reportCalls()
    await tick(60_000)
    expect(reportCalls()).toBe(settled)
  })

  it('announces the start and the end in one status region', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()], true, true))
    renderPage()
    const status = await screen.findByRole('status')
    await waitFor(() => expect(status).toHaveTextContent(RUNNING))
    server.report = report([container()])
    await tick(5_000)
    await waitFor(() => expect(status).toHaveTextContent(FINISHED))
    expect(screen.getAllByRole('status')).toHaveLength(1)
  })

  it('does not offer Scan now while a scan runs, and offers it again afterwards', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()], true, true))
    renderPage()
    expect(await screen.findByRole('button', { name: 'Scan now' })).toBeDisabled()
    server.report = report([container()])
    await tick(5_000)
    await waitFor(() => expect(screen.getByRole('button', { name: 'Scan now' })).toBeEnabled())
  })

  it('says nothing about a finished scan when none was seen running', async () => {
    mockServer(report([container()]))
    renderPage()
    await screen.findByText('web')
    expect(screen.queryByText(FINISHED)).not.toBeInTheDocument()
  })

  it('goes on polling after a failed poll', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()], true, true))
    renderPage()
    await screen.findByText(RUNNING)
    server.fail = new ApiError(502, 'bad gateway', 'UNREACHABLE')
    await tick(5_000)
    expect(await screen.findByRole('alert')).toBeInTheDocument()
    server.fail = undefined
    server.report = report([container()])
    await tick(5_000)
    expect(await screen.findByText(FINISHED)).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('polls after an accepted scan even when the first report request afterwards fails', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()]))
    server.scan = () => {
      server.fail = new ApiError(500, 'boom')
      return Promise.resolve(undefined)
    }
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    await screen.findByRole('alert')
    server.fail = undefined
    server.report = report([container()], true, true)
    const before = reportCalls()
    await tick(5_000)
    expect(reportCalls()).toBeGreaterThan(before)
    expect(screen.getByText(RUNNING)).toBeInTheDocument()
  })

  it.each([403, 404])('stops polling when the report answers %i', async (status) => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()], true, true))
    renderPage()
    await screen.findByText(RUNNING)
    server.fail = new ApiError(status, 'gone')
    await tick(5_000)
    const settled = reportCalls()
    await tick(60_000)
    expect(reportCalls()).toBe(settled)
  })

  it('stops polling when the page is left', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    mockServer(report([container()], true, true))
    renderPage()
    await screen.findByText(RUNNING)
    cleanup()
    const settled = reportCalls()
    await tick(60_000)
    expect(reportCalls()).toBe(settled)
  })

  it('stops polling the previous environment and announces nothing after a switch', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    mockServer(report([container()], true, true))
    renderPage('/environments/h1/vulnerabilities', '/environments/h2/vulnerabilities')
    await screen.findByText(RUNNING)
    fireEvent.click(screen.getByRole('link', { name: 'switch' }))
    expect(await screen.findByText('other')).toBeInTheDocument()
    expect(screen.queryByText(RUNNING)).not.toBeInTheDocument()
    expect(screen.queryByText(FINISHED)).not.toBeInTheDocument()
    const settled = reportCalls()
    await tick(60_000)
    expect(reportCalls()).toBe(settled)
  })

  it('does not call a finished scan a success when an image failed', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()], true, true))
    renderPage()
    await screen.findByText(RUNNING)
    server.report = report([container(), container({ containerId: 'c2', name: 'api', status: 'FAILED', errorCode: 'SCAN_TIMEOUT' })])
    await tick(5_000)
    const status = screen.getByRole('status')
    await waitFor(() => expect(status).toHaveTextContent('The scan has finished, but some images could not be checked.'))
    expect(screen.queryByText(FINISHED)).not.toBeInTheDocument()
  })

  it.each([
    ['a cooldown', new ApiError(429, 'too many', 'SCAN_COOLDOWN'), 'A scan ran recently. Try again in a few minutes.'],
    ['a failure to start', new ApiError(500, 'boom'), 'Could not start the scan.'],
  ])('drops the error of %s once another scan is running', async (_name, error, message) => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()]))
    server.scan = () => Promise.reject(error)
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText(message)).toBeInTheDocument()

    // someone else or the daily run started one; the page learns of it when it gets the focus again
    server.report = report([container()], true, true)
    await act(async () => {
      focusManager.setFocused(false)
      focusManager.setFocused(true)
    })
    expect(await screen.findByText(RUNNING)).toBeInTheDocument()
    expect(screen.queryByText(message)).not.toBeInTheDocument()

    server.report = report([container()])
    await tick(5_000)
    expect(await screen.findByText(FINISHED)).toBeInTheDocument()
    expect(screen.queryByText(message)).not.toBeInTheDocument()
  })

  it('takes back "already running" once that scan has finished', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const server = mockServer(report([container()]))
    server.scan = () => {
      server.report = report([container()], true, true)
      return Promise.reject(new ApiError(409, 'conflict', 'SCAN_RUNNING'))
    }
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText('A scan is already running for this environment.')).toBeInTheDocument()
    await waitFor(() => expect(screen.getByRole('button', { name: 'Scan now' })).toBeDisabled())
    server.report = report([container()])
    await tick(5_000)
    expect(await screen.findByText(FINISHED)).toBeInTheDocument()
    expect(screen.queryByText('A scan is already running for this environment.')).not.toBeInTheDocument()
  })

  it('shows no volumes link to a non-admin and keeps the raw code folded away', async () => {
    mockApi({ role: 'OPERATOR', report: report([container({ status: 'FAILED', errorCode: 'CACHE_VOLUME_NOT_OWNED', counts, findings: [], scannedAt: null })]) })
    renderPage()
    await screen.findByText(/did not create blocks scanning/)
    expect(screen.queryByRole('link', { name: 'Open volumes' })).toBeNull()
    expect(screen.getByText('Technical details').closest('details')).not.toHaveAttribute('open')
  })

  it('links the images hint to the images page when the container has no deployment', async () => {
    mockApi({ report: report([container({ deploymentId: null, findings: [finding({ hint: { kind: 'NEWER_IMAGE_AVAILABLE', text: 'x' } })] })]) })
    renderPage()
    await expandFirst()
    expect(screen.getByRole('link', { name: 'Go to images' })).toHaveAttribute('href', '/environments/h1/images')
  })

  it('says no scan has run yet, mentioning Scan now only to those who can scan', async () => {
    const unscanned = report([container({ status: 'NOT_SCANNED', counts, findings: [], scannedAt: null })])
    mockApi({ report: unscanned })
    renderPage()
    expect(await screen.findByText('No scan has run yet. The first daily scan runs on its own, or use Scan now.')).toBeInTheDocument()
    cleanup()
    mockApi({ role: 'VIEWER', report: unscanned })
    renderPage()
    expect(await screen.findByText('No scan has run yet. The first daily scan runs on its own.')).toBeInTheDocument()
  })

  it('does not say no scan has run when something was scanned', async () => {
    mockApi({ report: report([container()]) })
    renderPage()
    await screen.findByText('web')
    expect(screen.queryByText(/No scan has run yet/)).toBeNull()
  })

  it('offers an administrator to enable scanning from the empty state, and sends the PUT on confirm', async () => {
    mockApi({ report: report([], false) })
    const base = apiFetch.getMockImplementation()!
    apiFetch.mockImplementation((path: string, options?: { method?: string; body?: unknown }) =>
      path === '/hosts/h1/vulnerability-scan' ? Promise.resolve({}) : base(path, options),
    )
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Enable scanning' }))
    const dialog = await screen.findByRole('dialog')
    expect(dialog).toHaveTextContent(/mounts the Docker socket/i)
    fireEvent.click(within(dialog).getByRole('button', { name: 'Turn on' }))
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/vulnerability-scan', { method: 'PUT', body: { enabled: true } }))
  })

  it('offers no enable action to an operator', async () => {
    mockApi({ role: 'OPERATOR', report: report([], false) })
    renderPage()
    expect(await screen.findByText(/An administrator can enable scanning/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Enable scanning' })).toBeNull()
  })

  describe('deep links', () => {
    const two = report([
      container(),
      container({ containerId: 'c2', name: 'api', imageId: 'sha256:bbb', deploymentId: 'd2', findings: [finding({ cveId: 'CVE-2024-0002' })] }),
    ])

    it.each([
      ['container', '?container=c2'],
      ['image', '?image=sha256%3Abbb'],
      ['deployment', '?deployment=d2'],
    ])('opens, marks and focuses the row named by ?%s', async (_kind, query) => {
      mockApi({ report: two })
      renderPage(`/environments/h1/vulnerabilities${query}`)
      expect(await screen.findByRole('link', { name: 'CVE-2024-0002' })).toBeInTheDocument()
      const row = screen.getByText('api').closest('li')!
      expect(row).toHaveClass('vuln__item--target')
      expect(screen.getByRole('button', { name: 'Show findings for api' })).toHaveFocus()
      expect(screen.getByText('web').closest('li')).not.toHaveClass('vuln__item--target')
      expect(screen.queryByRole('link', { name: 'CVE-2024-0001' })).toBeNull()
    })

    it('scrolls the matching row into view with no animation under reduced motion', async () => {
      const scroll = vi.fn()
      Element.prototype.scrollIntoView = scroll
      window.matchMedia = ((q: string) => ({ matches: q.includes('reduce'), media: q }) as MediaQueryList) as typeof window.matchMedia
      mockApi({ report: two })
      renderPage('/environments/h1/vulnerabilities?container=c2')
      await screen.findByRole('link', { name: 'CVE-2024-0002' })
      expect(scroll).toHaveBeenCalledWith({ block: 'center', behavior: 'auto' })
      delete (window as { matchMedia?: unknown }).matchMedia
    })

    it('marks nothing without a deep link', async () => {
      mockApi({ report: two })
      renderPage()
      await screen.findByText('api')
      expect(document.querySelector('.vuln__item--target')).toBeNull()
    })
  })
})
