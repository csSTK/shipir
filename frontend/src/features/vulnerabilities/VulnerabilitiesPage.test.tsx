import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { SCAN_WAIT_CAP_MS, describeScanError } from './api.ts'
import { VulnerabilitiesPage } from './VulnerabilitiesPage.tsx'

const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

afterEach(() => {
  vi.useRealTimers()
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
const report = (containers: unknown[], scanEnabled = true) => ({ hostId: 'h1', scanEnabled, containers })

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

function renderPage(url = '/environments/h1/vulnerabilities') {
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[url]}>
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
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText(/Scan started/)).toBeInTheDocument()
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

describe('VulnerabilitiesPage polling after Scan now', () => {
  function reportCalls() {
    return apiFetch.mock.calls.filter(([p]) => p === '/hosts/h1/vulnerabilities').length
  }
  const tick = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms) })

  it('polls until the result changes, then stops', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    let current = report([container()])
    mockApi({ report: current })
    apiFetch.mockImplementation((path: string, options?: { method?: string }) => {
      if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'ADMIN', setupRequired: false })
      if (path === '/hosts') return Promise.resolve([{ id: 'h1', name: 'Local', connectionType: 'LOCAL', tags: [], canOperate: true }])
      if (options?.method === 'POST') return Promise.resolve(undefined)
      return Promise.resolve(current)
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText(/Scan started/)).toBeInTheDocument()
    const before = reportCalls()
    await tick(5_000)
    expect(reportCalls()).toBeGreaterThan(before)

    current = report([container({ scannedAt: '2026-12-02T10:00:00Z' })])
    await tick(5_000)
    await waitFor(() => expect(screen.queryByText(/Scan started/)).not.toBeInTheDocument())
    const settled = reportCalls()
    await tick(60_000)
    expect(reportCalls()).toBe(settled)
  })

  it('stops polling after the cap and says the scan takes longer', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    mockApi({ report: report([container()]) })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Scan now' }))
    expect(await screen.findByText(/Scan started/)).toBeInTheDocument()
    await tick(SCAN_WAIT_CAP_MS + 1_000)
    expect(await screen.findByText('The scan is taking longer than expected. Check back later.')).toBeInTheDocument()
    const settled = reportCalls()
    await tick(60_000)
    expect(reportCalls()).toBe(settled)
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
