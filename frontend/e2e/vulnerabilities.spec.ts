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
