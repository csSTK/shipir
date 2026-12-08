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

  await page.getByRole('button', { name: 'Scan now' }).click()
  await expect(page.getByRole('status')).toContainText('Scan started')
})

test('shows that scanning is off and offers no Scan now', async ({ page, api }) => {
  api.mock('GET', '/api/hosts/a/vulnerabilities', { body: { hostId: 'a', scanEnabled: false, containers: [] } })
  await page.goto('/environments/a/vulnerabilities')
  await expect(page.getByText('An administrator can enable scanning for this environment.')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Scan now' })).toHaveCount(0)
})

test('shows a 409 SCAN_RUNNING as a clear message', async ({ page, api }) => {
  api.mock('POST', '/api/hosts/a/vulnerabilities/scan', { status: 409, body: { code: 'SCAN_RUNNING', message: 'running' } })
  await page.goto('/environments/a/vulnerabilities')
  await page.getByRole('button', { name: 'Scan now' }).click()
  await expect(page.getByText('A scan is already running for this environment.')).toBeVisible()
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
  await expect(page).toHaveURL(/\/environments\/a\/vulnerabilities$/)
  await expect(page.getByRole('heading', { name: 'Vulnerabilities' })).toBeVisible()
})
