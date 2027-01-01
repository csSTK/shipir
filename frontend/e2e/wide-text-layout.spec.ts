import { expect, mockDeploymentCards, test } from './fixtures/api.ts'
import { widenText } from './fixtures/wide-text.ts'

// Layout leftovers with a wide system font (shipr-sdai.170): the deployment detail page must not scroll sideways
// at 320 px in German, and the action buttons must not leave Delete alone on a line. Checked with layout boxes.

const host = {
  id: 'a',
  name: 'Local',
  connectionType: 'LOCAL',
  endpoint: 'unix:///var/run/docker.sock',
  status: 'UP',
  error: null,
  dockerVersion: '27.1.2',
  cpus: 8,
  memoryBytes: 16 * 1024 ** 3,
  containers: { running: 0, stopped: 0, healthy: 0, unhealthy: 0 },
  images: 0,
  volumes: 0,
}
const BASE = '/api/hosts/a/managed-deployments'
const deployment = {
  id: 's1',
  name: 'shop',
  status: 'STOPPED',
  source: 'FILE',
  lastDeployedAt: null,
  createdAt: '2026-10-01T10:00:00Z',
  yaml: 'services:\n  web:\n    image: nginx',
  envKeys: [],
}
const git = {
  repoUrl: 'https://github.com/acme/shop.git',
  ref: 'main',
  composePath: 'compose.yaml',
  credentialId: null,
  lastCommitSha: 'abcdef1234567',
  autoUpdateEnabled: false,
  autoUpdateIntervalSeconds: 300,
  lastPolledAt: null,
  lastPollError: null,
}
const versions = [{ id: 'v1', source: 'MANUAL', commitSha: null, createdBy: 'ann', createdAt: '2026-10-01T10:00:00Z', current: true, deployed: true }]

function mockDetail(api: import('./fixtures/api.ts').ApiMock, source: 'FILE' | 'GIT' = 'FILE') {
  api.mock('GET', '/api/auth/me', { body: { username: 'u', role: 'ADMIN', setupRequired: false } })
  api.mock('GET', '/api/hosts/overview', { body: [host] })
  api.mock('GET', '/api/hosts/a/deployments', { body: [] })
  api.mock('GET', BASE, { body: [] })
  api.mock('GET', `${BASE}/s1`, { body: source === 'GIT' ? { ...deployment, source, git } : deployment })
  mockDeploymentCards(api, `${BASE}/s1`, versions)
}

test.beforeEach(({ page }) => widenText(page))

test.describe('deployment detail with wide text, German', () => {
  test.use({ viewport: { width: 320, height: 800 }, locale: 'de-DE' })

  test('does not scroll sideways', async ({ page, api }) => {
    mockDetail(api)
    await page.goto('/environments/a/deployments/s1')
    await expect(page.getByRole('region', { name: 'Konfigurationsdateien' })).toBeVisible()
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
    expect(overflow).toBe(0)
  })
})

// FILE and GIT deployments both show four header actions; the grid must also hold Delete next to a partner for each.
for (const source of ['FILE', 'GIT'] as const) {
  for (const width of [320, 375]) {
    test.describe(`${source} deployment actions at ${width}px`, () => {
      test.use({ viewport: { width, height: 800 } })

      test('Delete shares its line with another action', async ({ page, api }) => {
        mockDetail(api, source)
        await page.goto('/environments/a/deployments/s1')
        const del = page.getByRole('button', { name: 'Delete', exact: true })
        await expect(del).toBeVisible()
        const tops = await page.locator('.sd-actions--header button').evaluateAll((els) => els.map((el) => Math.round(el.getBoundingClientRect().top)))
        const deleteTop = Math.round((await del.boundingBox())!.y)
        expect(tops.filter((t) => t === deleteTop).length).toBeGreaterThan(1)
      })
    })
  }
}

// German labels are the longest ("Pullen & aktualisieren", "Pullen & neu deployen"): at 320 px with wide text every
// header button must stay inside the actions box, not touch a neighbour and not cut off its own text.
for (const source of ['FILE', 'GIT'] as const) {
  test.describe(`${source} deployment actions in German at 320px`, () => {
    test.use({ viewport: { width: 320, height: 800 }, locale: 'de-DE' })

    test('buttons stay inside the row, apart from each other, with no clipped text', async ({ page, api }) => {
      mockDetail(api, source)
      await page.goto('/environments/a/deployments/s1')
      await expect(page.locator('.sd-actions--header button').first()).toBeVisible()
      const { box, buttons } = await page.evaluate(() => {
        const rect = (el: Element) => {
          const r = el.getBoundingClientRect()
          return { left: r.left, right: r.right, top: r.top, bottom: r.bottom }
        }
        const row = document.querySelector('.sd-actions--header')!
        return {
          box: rect(row),
          buttons: [...row.querySelectorAll('button')].map((b) => ({ ...rect(b), overflow: b.scrollWidth - b.clientWidth })),
        }
      })
      expect(buttons.length).toBe(4)
      const eps = 0.5
      for (const b of buttons) {
        expect(b.left).toBeGreaterThanOrEqual(box.left - eps)
        expect(b.right).toBeLessThanOrEqual(box.right + eps)
        expect(b.overflow).toBeLessThanOrEqual(0)
      }
      for (let i = 0; i < buttons.length; i++) {
        for (let j = i + 1; j < buttons.length; j++) {
          const a = buttons[i]
          const c = buttons[j]
          const intersects = a.left < c.right - eps && c.left < a.right - eps && a.top < c.bottom - eps && c.top < a.bottom - eps
          expect(intersects, `buttons ${i} and ${j} overlap`).toBe(false)
        }
      }
    })
  })
}
