import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { HostOverview } from '../../features/hosts/index.ts'
import { apiFetch } from '../../shared/api/client.ts'
import appSource from '../App.tsx?raw'
import { EnvironmentSwitcher } from './EnvironmentSwitcher.tsx'

vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: vi.fn(),
}))

afterEach(() => {
  cleanup()
  vi.resetAllMocks()
})

const env = (id: string, name: string, tags: string[]): HostOverview => ({
  id,
  name,
  connectionType: 'TCP',
  endpoint: `tcp://${id}.example:2376`,
  status: 'UP',
  error: null,
  dockerVersion: '27.0.0',
  cpus: 4,
  memoryBytes: 8 * 1024 ** 3,
  containers: { running: 0, stopped: 0, healthy: 0, unhealthy: 0 },
  images: 0,
  volumes: 0,
  tags,
})

function renderSwitcher(envs: HostOverview[], path = '/environments/berlin/images') {
  vi.mocked(apiFetch).mockResolvedValue(envs)
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route
            path="/environments/:id/*"
            element={
              <>
                <EnvironmentSwitcher />
                <Location />
              </>
            }
          />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

function Location() {
  const { pathname, search, hash } = useLocation()
  return <output>{pathname + search + hash}</output>
}

/** Menu children in order: 'sep' for a separator, otherwise the item label. */
async function menuSequence(): Promise<string[]> {
  fireEvent.keyDown(await screen.findByRole('button', { name: /Environment: / }), { key: 'Enter' })
  const menu = await screen.findByRole('menu')
  return Array.from(menu.children).map((child) =>
    child.getAttribute('role') === 'separator' ? 'sep' : (child.textContent ?? ''),
  )
}

describe('EnvironmentSwitcher grouping', () => {
  it('groups environments by their first tag, untagged last, with a separator between groups', async () => {
    renderSwitcher([
      env('berlin', 'Berlin', ['eu']),
      env('staging', 'Staging', []),
      env('tokyo', 'Tokyo', ['apac']),
      env('local', 'Local', ['eu', 'prod']),
    ])

    expect(await menuSequence()).toEqual(['apac', 'Tokyo', 'sep', 'eu', 'Berlin', 'Local', 'sep', 'Staging'])
  })

  it('shows no separator when every environment shares the same group', async () => {
    renderSwitcher([env('berlin', 'Berlin', ['eu']), env('local', 'Local', ['eu'])])

    expect(await menuSequence()).toEqual(['eu', 'Berlin', 'Local'])
  })

  it('names each tagged group after its tag and gives the untagged group no label', async () => {
    renderSwitcher([env('berlin', 'Berlin', ['eu']), env('staging', 'Staging', [])])

    fireEvent.keyDown(await screen.findByRole('button', { name: /Environment: / }), { key: 'Enter' })
    expect(await screen.findByRole('group', { name: 'eu' })).toBeInTheDocument()
    expect(screen.getAllByRole('group')).toHaveLength(1)
  })
})

/** Every environment route of App.tsx (below `/environments/:id`) and where switching from it leads. */
const SWITCH_TARGETS: Record<string, string> = {
  '': '',
  '/deployments': '/deployments',
  '/deployments/:deploymentId': '/deployments',
  '/stacks': '/stacks',
  '/stacks/:deploymentId': '/stacks',
  '/containers': '/containers',
  '/containers/:cid': '/containers',
  '/containers/:cid/logs': '/containers',
  '/containers/:cid/console': '/containers',
  '/images': '/images',
  '/networks': '/networks',
  '/volumes': '/volumes',
  '/domains': '/domains',
  '/vulnerabilities': '/vulnerabilities',
}

async function switchTo(name: string) {
  fireEvent.keyDown(await screen.findByRole('button', { name: /Environment: / }), { key: 'Enter' })
  fireEvent.click(await screen.findByRole('menuitem', { name }))
}

describe('EnvironmentSwitcher switching', () => {
  const envs = [env('berlin', 'Berlin', []), env('tokyo', 'Tokyo', [])]

  it('covers every environment route of the app', () => {
    const routes = [...appSource.matchAll(/path="\/environments\/:id([^"]*)"/g)].map((m) => m[1])
    // `/*` is the host events subscription match, not a page.
    expect(routes.filter((r) => r !== '/*').sort()).toEqual(Object.keys(SWITCH_TARGETS).sort())
  })

  it.each(Object.entries(SWITCH_TARGETS))('switching from "%s" lands on "%s" of the new environment', async (route, target) => {
    renderSwitcher(envs, `/environments/berlin${route.replace(/:\w+/g, 'abc123')}`)

    await switchTo('Tokyo')

    expect(screen.getByRole('status', { hidden: true })).toHaveTextContent(new RegExp(`^/environments/tokyo${target}$`))
  })

  it('drops the query string and fragment of the old page', async () => {
    renderSwitcher(envs, '/environments/berlin/vulnerabilities?image=abc123#top')

    await switchTo('Tokyo')

    expect(screen.getByRole('status', { hidden: true })).toHaveTextContent(/^\/environments\/tokyo\/vulnerabilities$/)
  })

  it('stays on the open page when the current environment is chosen again', async () => {
    renderSwitcher(envs, '/environments/berlin/containers/abc123/console?shell=sh')

    await switchTo('Berlin')

    expect(screen.getByRole('status', { hidden: true })).toHaveTextContent(/^\/environments\/berlin\/containers\/abc123\/console\?shell=sh$/)
  })
})
