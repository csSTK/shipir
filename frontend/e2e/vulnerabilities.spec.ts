import { expect, test } from './fixtures/api.ts'

const finding = {
  cveId: 'CVE-2024-0001',
  severity: 'HIGH',
  packageName: 'openssl',
  installedVersion: '3.0.1',
  fixedVersion: '3.0.9',
  primaryUrl: 'https://avd.example/CVE-2024-0001',
  title: 'Buffer overflow',
  hint: { kind: 'FIX_AVAILABLE', text: 'Upgrade openssl' },
}
const report = {
  hostId: 'a',
  scanEnabled: true,
  scanRunning: false,
  containers: [
    {
      containerId: 'c1',
      name: 'web',
      image: 'nginx:1.25',
      imageId: 'sha256:aaa',
      deploymentId: null,
      deploymentName: null,
      status: 'OK',
      errorCode: null,
      scannedAt: '2026-12-01T10:00:00Z',
      dbVersion: '2026-12-01',
      truncated: false,
      stale: false,
      counts: { critical: 0, high: 1, medium: 0, low: 0, unknown: 0 },
      findings: [finding],
    },
  ],
}

test.beforeEach(({ api }) => {
  api.mock('GET', '/api/auth/me', { body: { username: 'admin', role: 'ADMIN', setupRequired: false } })
  api.mock('GET', '/api/hosts/overview', { body: [] })
  api.mock('GET', '/api/hosts', { body: [{ ...scanHost(true), canOperate: true }] })
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: report })
})

test('expands a container, shows the fix advice and starts a scan', async ({ page, api }) => {
  api.mock('POST', '/api/hosts/a/vulnerabilities/scan', { status: 202 })
  await page.goto('/environments/a/vulnerabilities')
  await page.getByRole('button', { name: 'Show findings for web' }).click()
  await expect(page.getByRole('link', { name: 'CVE-2024-0001' })).toBeVisible()
  await expect(page.getByText('Fixed in openssl 3.0.9: rebuild or upgrade the base image.')).toBeVisible()

  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: { ...report, scanRunning: true } })
  await page.getByRole('button', { name: 'Scan now' }).click()
  await expect(page.getByRole('status')).toContainText('A scan is running')
})

test('keeps refreshing while the scan runs and says when it has finished', async ({ page, api }) => {
  const [web] = report.containers
  const scanned = (first: string, second: string, scanRunning: boolean) => ({
    ...report,
    scanRunning,
    containers: [
      { ...web, scannedAt: first },
      { ...web, containerId: 'c2', name: 'api', imageId: 'sha256:bbb', scannedAt: second, findings: [], counts: { ...web.counts, high: 0 } },
    ],
  })
  const before = '2026-12-01T10:00:00Z'
  const after = '2026-12-02T10:00:00Z'
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: scanned(before, before, true) })
  await page.clock.install()
  await page.goto('/environments/a/vulnerabilities')
  await expect(page.getByRole('status')).toContainText('A scan is running')
  await expect(page.getByRole('button', { name: 'Scan now' })).toBeDisabled()

  // the first of two images is done: the page goes on refreshing
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: scanned(after, before, true) })
  const first = page.waitForResponse('**/api/hosts/a/vulnerabilities')
  await page.clock.runFor(5_000)
  await first
  await expect(page.getByRole('status')).toContainText('A scan is running')

  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: scanned(after, after, false) })
  await page.clock.runFor(5_000)
  await expect(page.getByRole('status')).toContainText('The scan has finished.')
  await expect(page.getByRole('button', { name: 'Scan now' })).toBeEnabled()
})

test('shows that scanning is off and offers no Scan now', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: { hostId: 'a', scanEnabled: false, containers: [] } })
  await page.goto('/environments/a/vulnerabilities')
  await expect(page.getByText('Turn it on to scan the images of the running containers once a day.')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Enable scanning' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Scan now' })).toHaveCount(0)
})

test('shows a 409 SCAN_RUNNING as a clear message', async ({ page, api }) => {
  api.mock('POST', '/api/hosts/a/vulnerabilities/scan', { status: 409, body: { code: 'SCAN_RUNNING', message: 'running' } })
  await page.goto('/environments/a/vulnerabilities')
  await page.getByRole('button', { name: 'Scan now' }).click()
  await expect(page.getByText('A scan is already running for this environment.')).toBeVisible()
})

test('shows a 429 SCAN_COOLDOWN as a clear message', async ({ page, api }) => {
  // the mock fixture sends no headers, so this is the text without a Retry-After; the wait text is a unit test
  api.mock('POST', '/api/hosts/a/vulnerabilities/scan', {
    status: 429,
    body: { code: 'SCAN_COOLDOWN', message: 'recent' },
  })
  await page.goto('/environments/a/vulnerabilities')
  await page.getByRole('button', { name: 'Scan now' }).click()
  await expect(page.getByText('A scan ran recently. Try again in a few minutes.')).toBeVisible()
})

const scanHost = (enabled: boolean) => ({
  id: 'a',
  name: 'Local',
  connectionType: 'LOCAL',
  host: null,
  port: null,
  tls: false,
  createdAt: '2026-10-01T10:00:00Z',
  tags: [],
  vulnerabilityScanEnabled: enabled,
})
const overviewHost = {
  id: 'a',
  name: 'Local',
  connectionType: 'LOCAL',
  endpoint: 'unix:///var/run/docker.sock',
  status: 'UP',
  error: null,
  dockerVersion: '27.1.2',
  cpus: 8,
  memoryBytes: 16 * 1024 ** 3,
  containers: { running: 1, stopped: 0, healthy: 0, unhealthy: 0 },
  images: 1,
  volumes: 0,
  tags: [],
}

test('an admin turns scanning on after reading the warning', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/overview', { body: [overviewHost] })
  api.mock('GET', '/api/hosts', { body: [scanHost(false)] })
  api.mock('PUT', '/api/hosts/a/vulnerability-scan', { body: scanHost(true) })
  await page.goto('/')
  await page.getByRole('button', { name: 'Actions for Local' }).click()
  await page.getByRole('menuitem', { name: 'Turn on vulnerability scanning' }).click()
  const dialog = page.getByRole('dialog', { name: 'Turn on vulnerability scanning?' })
  await expect(dialog).toContainText('mounts the Docker socket')
  await expect(dialog).toContainText('downloads the scanner image and the vulnerability database')
  const request = page.waitForRequest((r) => r.method() === 'PUT' && r.url().endsWith('/hosts/a/vulnerability-scan'))
  await dialog.getByRole('button', { name: 'Turn on' }).click()
  expect((await request).postDataJSON()).toEqual({ enabled: true })
  await expect(dialog).toBeHidden()
})

test('a badge on the containers page leads to the Vulnerabilities page', async ({ page, api }) => {
  const base = { image: 'nginx:1.25', status: 'Up', health: null, created: '2026-10-01T10:00:00Z', ports: [], composeProject: null, composeService: null }
  api.mock('GET', '/api/hosts', { body: [scanHost(true)] })
  api.mock('GET', '/api/hosts/a/containers', { body: [{ ...base, id: 'c1', name: 'web', state: 'running' }] })
  api.mock('GET', '/api/hosts/a/images', { body: [] })
  api.mock('GET', '/api/hosts/a/deployments', { body: [] })
  api.mock('GET', '/api/hosts/a/vulnerabilities/summary', {
    body: {
      scanEnabled: true,
      images: [],
      deployments: [],
      containers: [
        { containerId: 'c1', imageId: 'sha256:aaa', deploymentId: null, status: 'OK', errorCode: null, counts: { critical: 0, high: 1, medium: 0, low: 0, unknown: 0 } },
      ],
    },
  })
  await page.goto('/environments/a/containers')
  await page.getByRole('link', { name: 'High 1, 1 vulnerability in web, open the vulnerability report' }).click()
  await expect(page).toHaveURL(/\/environments\/a\/vulnerabilities\?container=c1$/)
  await expect(page.getByRole('heading', { name: 'Vulnerabilities' })).toBeVisible()
})

const counts = { critical: 0, high: 0, medium: 0, low: 0, unknown: 0 }
const row = (over: Record<string, unknown>) => ({
  containerId: 'c1',
  name: 'web',
  image: 'nginx:1.25',
  imageId: 'sha256:aaa',
  deploymentId: null,
  deploymentName: null,
  status: 'OK',
  errorCode: null,
  scannedAt: '2026-12-01T10:00:00Z',
  dbVersion: '2026-12-01',
  truncated: false,
  stale: false,
  counts: { ...counts, high: 1 },
  findings: [finding],
  ...over,
})
const two = {
  hostId: 'a',
  scanEnabled: true,
  containers: [row({}), row({ containerId: 'c2', name: 'api', image: 'app:2', imageId: 'sha256:bbb', deploymentId: 'd2', findings: [{ ...finding, cveId: 'CVE-2024-0002' }] })],
}

for (const [label, role, canOperate] of [
  ['a viewer', 'VIEWER', false],
  ['an operator with deployment grants only', 'OPERATOR', false],
] as const) {
  test(`${label} sees the report but no Scan now and no scanning toggle`, async ({ page, api }) => {
    api.mock('GET', '/api/auth/me', { body: { username: 'u', role, setupRequired: false } })
    api.mock('GET', '/api/hosts', { body: [{ ...scanHost(true), canOperate }] })
    await page.goto('/environments/a/vulnerabilities')
    await expect(page.getByRole('button', { name: 'Show findings for web' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Scan now' })).toHaveCount(0)
    await page.goto('/')
    await expect(page.getByRole('button', { name: 'Actions for Local' })).toHaveCount(0)
  })
}

test('enabling scanning ends on the report with a no-scan-yet line', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/overview', { body: [overviewHost] })
  api.mock('GET', '/api/hosts', { body: [{ ...scanHost(false), canOperate: true }] })
  api.mock('PUT', '/api/hosts/a/vulnerability-scan', { body: scanHost(true) })
  api.mock('GET', '/api/hosts/a/vulnerabilities', {
    body: { hostId: 'a', scanEnabled: true, containers: [row({ status: 'NOT_SCANNED', scannedAt: null, dbVersion: null, counts, findings: [] })] },
  })
  await page.goto('/')
  await page.getByRole('button', { name: 'Actions for Local' }).click()
  await page.getByRole('menuitem', { name: 'Turn on vulnerability scanning' }).click()
  await page.getByRole('dialog').getByRole('button', { name: 'Turn on' }).click()
  await expect(page).toHaveURL(/\/environments\/a\/vulnerabilities$/)
  await expect(page.getByText('No scan has run yet. The first daily scan runs on its own, or use Scan now.')).toBeVisible()
})

test('an admin can enable scanning from the empty state of the page', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: { hostId: 'a', scanEnabled: false, containers: [] } })
  api.mock('PUT', '/api/hosts/a/vulnerability-scan', { body: scanHost(true) })
  await page.goto('/environments/a/vulnerabilities')
  await page.getByRole('button', { name: 'Enable scanning' }).click()
  const request = page.waitForRequest((r) => r.method() === 'PUT' && r.url().endsWith('/hosts/a/vulnerability-scan'))
  await page.getByRole('dialog').getByRole('button', { name: 'Turn on' }).click()
  expect((await request).postDataJSON()).toEqual({ enabled: true })
})

test('a failed scan from a foreign cache volume points an admin to the volumes', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/a/vulnerabilities', {
    body: { hostId: 'a', scanEnabled: true, containers: [row({ status: 'FAILED', errorCode: 'CACHE_VOLUME_NOT_OWNED', counts, findings: [], scannedAt: null })] },
  })
  api.mock('GET', '/api/hosts/a/volumes', { body: [] })
  await page.goto('/environments/a/vulnerabilities')
  await expect(page.getByText(/did not create blocks scanning/)).toBeVisible()
  await expect(page.getByText('CACHE_VOLUME_NOT_OWNED')).toBeHidden()
  await page.getByText('Technical details').click()
  await expect(page.getByText('CACHE_VOLUME_NOT_OWNED')).toBeVisible()
  await page.getByRole('link', { name: 'Open volumes' }).click()
  await expect(page).toHaveURL(/\/environments\/a\/volumes$/)
})

test('a deep link opens, marks and focuses the matching row', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: two })
  await page.goto('/environments/a/vulnerabilities?container=c2')
  await expect(page.getByRole('link', { name: 'CVE-2024-0002' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Show findings for api' })).toBeFocused()
  await expect(page.getByRole('link', { name: 'CVE-2024-0001' })).toHaveCount(0)
})

test('a vulnerability notification leads to the report of its deployment', async ({ page, api }) => {
  api.mock('GET', '/api/notifications', {
    body: {
      content: [
        {
          id: 'n1',
          type: 'VULNERABILITIES_FOUND',
          hostId: 'a',
          hostName: 'Local',
          deploymentId: 'd2',
          deploymentName: 'shop',
          containerId: null,
          containerName: null,
          message: 'x',
          read: false,
          createdAt: new Date().toISOString(),
        },
      ],
      totalElements: 1,
    },
  })
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: two })
  await page.goto('/notifications')
  await page.getByRole('link', { name: 'View vulnerabilities' }).click()
  await expect(page).toHaveURL(/\/environments\/a\/vulnerabilities\?deployment=d2$/)
  await expect(page.getByRole('link', { name: 'CVE-2024-0002' })).toBeVisible()
})

test('an image badge leads to the report with that image opened', async ({ page, api }) => {
  api.mock('GET', '/api/hosts', { body: [scanHost(true)] })
  api.mock('GET', '/api/hosts/a/images', {
    body: [{ id: 'sha256:bbb', repoTags: ['app:2'], size: 1024, created: '2026-10-01T10:00:00Z', inUse: true }],
  })
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: two })
  api.mock('GET', '/api/hosts/a/vulnerabilities/summary', {
    body: {
      scanEnabled: true,
      containers: [],
      deployments: [],
      images: [{ imageId: 'sha256:bbb', status: 'OK', errorCode: null, counts: { ...counts, high: 1 } }],
    },
  })
  await page.goto('/environments/a/images')
  await page.getByRole('link', { name: /High 1, 1 vulnerability in app:2/ }).click()
  await expect(page.getByRole('link', { name: 'CVE-2024-0002' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'CVE-2024-0001' })).toHaveCount(0)
})
