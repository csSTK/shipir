import type { Page } from '@playwright/test'
import { expect, test, type ApiMock } from './fixtures/api.ts'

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
  containers: { running: 1, stopped: 1, healthy: 0, unhealthy: 0 },
  images: 0,
  volumes: 0,
}
const base = { image: 'nginx:1', status: 'Up', health: null, created: '2026-10-01T10:00:00Z', ports: [], composeProject: null, composeService: null }
const containers = [
  { ...base, id: 'c1', name: 'web', state: 'running' },
  { ...base, id: 'c2', name: 'old', state: 'exited' },
]
const session = { sessionId: 's1', output: '/topic/exec/s1', input: '/app/exec/s1/input', resize: '/app/exec/s1/resize' }

const stompFrame = (command: string, headers: Record<string, string>, body = '') =>
  `${command}\n${Object.entries(headers).map(([k, v]) => `${k}:${v}`).join('\n')}\n\n${body}\0`

/** Minimal STOMP broker: pushes output on SUBSCRIBE and records SEND frames (destination + body). */
async function mockBroker(page: Page) {
  const sends: { destination: string; body: string }[] = []
  await page.routeWebSocket('**/ws', (ws) => {
    ws.onMessage((raw) => {
      const text = String(raw)
      if (text.startsWith('CONNECT') || text.startsWith('STOMP')) {
        ws.send(stompFrame('CONNECTED', { version: '1.2', 'heart-beat': '0,0' }))
      } else if (text.startsWith('SUBSCRIBE')) {
        const id = /\nid:([^\n]*)/.exec(text)?.[1] ?? '0'
        const out = (body: object) =>
          ws.send(stompFrame('MESSAGE', { subscription: id, destination: session.output, 'message-id': String(Math.random()) }, JSON.stringify(body)))
        out({ seq: 1, type: 'OUTPUT', data: Buffer.from('prompt$ ').toString('base64') })
      } else if (text.startsWith('SEND')) {
        const [head, ...rest] = text.split('\n\n')
        const destination = /destination:([^\n]*)/.exec(head)?.[1] ?? ''
        sends.push({ destination, body: rest.join('\n\n').replace(/\0$/, '') })
      }
    })
  })
  return sends
}

function asRole(api: ApiMock, role: string) {
  api.mock('GET', '/api/auth/me', { body: { username: 'u', role, setupRequired: false } })
  api.mock('GET', '/api/hosts/overview', { body: [host] })
  api.mock('GET', '/api/hosts/a/containers', { body: containers })
  api.mock('GET', '/api/hosts/a/images', { body: [] })
  api.mock('GET', '/api/hosts/a/deployments', { body: [] })
}

test('admin opens a console from a running container, sees output, typing and resize are sent', async ({ page, api }) => {
  asRole(api, 'ADMIN')
  api.mock('POST', '/api/hosts/a/containers/c1/exec', { status: 201, body: session })
  const sends = await mockBroker(page)
  await page.goto('/environments/a/containers')
  await expect(page.getByRole('button', { name: 'Console old' })).toHaveCount(0)
  await page.getByRole('button', { name: 'Console web' }).click()
  await expect(page).toHaveURL(/\/environments\/a\/containers\/c1\/console$/)
  await page.getByRole('button', { name: 'Connect' }).click()
  await expect(page.getByRole('status')).toHaveText('Connected')
  await expect(page.locator('.xterm-rows')).toContainText('prompt$')
  await page.keyboard.type('ls')
  await expect.poll(() => sends.filter((s) => s.destination === session.input).map((s) => s.body).join('')).toBe('ls')
  await page.setViewportSize({ width: 700, height: 500 })
  await expect.poll(() => sends.some((s) => s.destination === session.resize && /"cols":\d+/.test(s.body))).toBe(true)
  await page.getByRole('button', { name: 'Disconnect' }).click()
  await expect(page.getByRole('status')).toHaveText('Disconnected')
})

test('a large paste is sent in several small frames that add up to the pasted text', async ({ page, api }) => {
  asRole(api, 'ADMIN')
  api.mock('POST', '/api/hosts/a/containers/c1/exec', { status: 201, body: session })
  const sends = await mockBroker(page)
  await page.goto('/environments/a/containers/c1/console')
  await page.getByRole('button', { name: 'Connect' }).click()
  await expect(page.getByRole('status')).toHaveText('Connected')
  const paste = 'echo grüße-€ '.repeat(1600)
  await page.locator('.xterm-helper-textarea').evaluate((el, text) => {
    const data = new DataTransfer()
    data.setData('text/plain', text)
    el.dispatchEvent(new ClipboardEvent('paste', { clipboardData: data, bubbles: true }))
  }, paste)
  const frames = () => sends.filter((s) => s.destination === session.input)
  await expect.poll(() => frames().map((s) => s.body).join('')).toBe(paste)
  expect(frames().length).toBeGreaterThan(1)
  for (const f of frames()) expect(Buffer.byteLength(f.body)).toBeLessThanOrEqual(4096)
})

test('shows the server error when the container is not running', async ({ page, api }) => {
  asRole(api, 'ADMIN')
  api.mock('POST', '/api/hosts/a/containers/c1/exec', { status: 409, body: { code: 'INVALID_CONTAINER_STATE', message: 'x' } })
  await mockBroker(page)
  await page.goto('/environments/a/containers/c1/console')
  await page.getByRole('button', { name: 'Connect' }).click()
  await expect(page.getByRole('alert')).toContainText('not running')
  await expect(page.getByRole('status')).toHaveText('Not connected')
})

for (const [role, operatorEnabled] of [['OPERATOR', false], ['VIEWER', false], ['VIEWER', true]] as const) {
  test(`${role} has no console link and is not allowed on the route (operator exec ${operatorEnabled})`, async ({ page, api }) => {
    asRole(api, role)
    api.mock('GET', '/api/exec/capabilities', { body: { operatorEnabled } })
    await page.goto('/environments/a/containers')
    await expect(page.getByRole('button', { name: 'Logs web' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Console web' })).toHaveCount(0)
    await page.goto('/environments/a/containers/c1/console')
    await expect(page.getByRole('button', { name: 'Connect' })).toHaveCount(0)
    await expect(page.getByRole('heading', { name: 'Not allowed' })).toBeVisible()
  })
}

test('OPERATOR sees the console link when operator exec is enabled and gets a clear message on 403', async ({ page, api }) => {
  asRole(api, 'OPERATOR')
  api.mock('GET', '/api/exec/capabilities', { body: { operatorEnabled: true } })
  api.mock('GET', '/api/exec/access', { body: { hostOperable: true, operableProjects: [] } })
  api.mock('POST', '/api/hosts/a/containers/c1/exec', { status: 403, body: { code: 'FORBIDDEN', message: 'x' } })
  await mockBroker(page)
  await page.goto('/environments/a/containers')
  await expect(page.getByRole('button', { name: 'Console old' })).toHaveCount(0)
  await page.getByRole('button', { name: 'Console web' }).click()
  await expect(page).toHaveURL(/\/environments\/a\/containers\/c1\/console$/)
  await page.getByRole('button', { name: 'Connect' }).click()
  await expect(page.getByRole('alert')).toContainText("You don't have permission to open a console for this container")
  await expect(page.getByRole('status')).toHaveText('Not connected')
})

test('OPERATOR without OPERATE on the host or deployment sees no console link', async ({ page, api }) => {
  asRole(api, 'OPERATOR')
  api.mock('GET', '/api/exec/capabilities', { body: { operatorEnabled: true } })
  api.mock('GET', '/api/exec/access', { body: { hostOperable: false, operableProjects: [] } })
  await page.goto('/environments/a/containers')
  await expect(page.getByRole('button', { name: 'Logs web' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Console web' })).toHaveCount(0)
  await page.goto('/environments/a/containers/c1/console')
  await expect(page.getByRole('button', { name: 'Connect' })).toHaveCount(0)
  await expect(page.getByRole('heading', { name: 'Not allowed' })).toBeVisible()
})

test('switching the environment leaves the console for the containers of the new one', async ({ page, api }) => {
  asRole(api, 'ADMIN')
  api.mock('GET', '/api/hosts/overview', { body: [host, { ...host, id: 'b', name: 'Remote' }] })
  api.mock('GET', '/api/hosts/b/containers', { body: [{ ...base, id: 'c9', name: 'other', state: 'running' }] })
  api.mock('GET', '/api/hosts/b/images', { body: [] })
  api.mock('GET', '/api/hosts/b/deployments', { body: [] })
  api.mock('POST', '/api/hosts/a/containers/c1/exec', { status: 201, body: session })
  await mockBroker(page)
  await page.goto('/environments/a/containers/c1/console')
  await page.getByRole('button', { name: 'Connect' }).click()
  await expect(page.getByRole('status')).toHaveText('Connected')
  await page.getByRole('button', { name: /^Environment:/ }).click()
  await page.getByRole('menuitem', { name: 'Remote' }).click()
  await expect(page).toHaveURL(/\/environments\/b\/containers$/)
  await expect(page.getByRole('button', { name: 'Console other' })).toBeVisible()
  await expect(page.locator('.xterm')).toHaveCount(0)
})
