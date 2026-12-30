import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { deploymentCardAnswer } from '../../test/deploymentCards.ts'
import { DeploymentDetailPage } from './DeploymentDetailPage.tsx'

vi.mock('../../shared/realtime/stomp.ts', () => ({ subscribeToTopic: () => () => {} }))

const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

afterEach(() => {
  cleanup()
  apiFetch.mockReset()
})

const BASE = '/hosts/h1/managed-deployments'
const make = (id: string, name: string, image: string) => ({
  id,
  name,
  status: 'RUNNING',
  source: 'FILE',
  lastDeployedAt: '2026-10-02T10:00:00Z',
  createdAt: '2026-10-01T10:00:00Z',
  yaml: `services:\n  web:\n    image: ${image}`,
  envKeys: ['TOKEN'],
})
const deployments = [make('a1', 'app-one', 'nginx'), make('a2', 'app-two', 'httpd')]
const versions = [
  { id: 'v1', source: 'MANUAL', commitSha: null, createdBy: 'ann', createdAt: '2026-10-02T10:00:00Z', current: true, deployed: true },
]

function serve() {
  apiFetch.mockImplementation((path: string, init?: { method?: string }) => {
    const method = init?.method ?? 'GET'
    if (path === '/auth/me') return Promise.resolve({ username: 'u', role: 'OPERATOR', setupRequired: false })
    for (const d of deployments) {
      const base = `${BASE}/${d.id}`
      if (path === base) return Promise.resolve(d)
      if (path === `${base}/env`) return Promise.resolve({ entries: [{ key: 'TOKEN', value: `secret-of-${d.name}` }] })
      if (method === 'POST' && path === `${base}/deploy`) return Promise.resolve({ runId: `run-of-${d.name}`, versionId: 'v1' })
      const card = deploymentCardAnswer(path, base, versions)
      if (card) return Promise.resolve(card.body)
    }
    return Promise.reject(new ApiError(404, 'x', 'NOT_FOUND'))
  })
}

function Jump() {
  const navigate = useNavigate()
  return deployments.map((d) => (
    <button key={d.id} onClick={() => navigate(`/environments/h1/deployments/${d.id}`)}>
      jump to {d.name}
    </button>
  ))
}

/** Renders app-one with both deployments already in the query cache, so switching shows no loading state. */
async function renderWithBothCached() {
  serve()
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={['/environments/h1/deployments/a2']}>
        <Jump />
        <Routes>
          <Route path="/environments/:id/deployments/:deploymentId" element={<DeploymentDetailPage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  )
  await screen.findByRole('heading', { name: 'app-two' })
  jumpTo('app-one')
  await screen.findByRole('heading', { name: 'app-one' })
}

function jumpTo(name: string) {
  fireEvent.click(screen.getByRole('button', { name: `jump to ${name}` }))
}

const writes = () => apiFetch.mock.calls.filter(([, init]) => (init as { method?: string } | undefined)?.method === 'PUT')

describe('DeploymentDetailPage switching deployments', () => {
  it('drops the open editor and its variables when another deployment is shown', async () => {
    await renderWithBothCached()
    fireEvent.click(await screen.findByRole('button', { name: 'Edit' }))
    fireEvent.change(screen.getByLabelText('Compose file'), { target: { value: 'services:\n  edited-one: {}' } })
    fireEvent.click(screen.getByRole('button', { name: 'Edit variables' }))
    expect(await screen.findByDisplayValue('secret-of-app-one')).toBeInTheDocument()

    jumpTo('app-two')

    expect(screen.getByRole('heading', { name: 'app-two' })).toBeInTheDocument()
    expect(screen.getByLabelText('Compose file')).toHaveDisplayValue(/image: httpd/)
    expect(screen.getByLabelText('Compose file')).toHaveAttribute('readonly')
    expect(screen.queryByDisplayValue('secret-of-app-one')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Save' })).not.toBeInTheDocument()
    await waitFor(() => expect(screen.getByRole('button', { name: 'Deploy' })).toBeEnabled())
    expect(writes()).toHaveLength(0)
  })

  it('does not keep the run output of the previous deployment', async () => {
    await renderWithBothCached()
    const deploy = screen.getByRole('button', { name: 'Deploy' })
    await waitFor(() => expect(deploy).toBeEnabled())
    fireEvent.click(deploy)
    expect(await screen.findByLabelText('Deployment output')).toBeInTheDocument()

    jumpTo('app-two')

    expect(screen.getByRole('heading', { name: 'app-two' })).toBeInTheDocument()
    expect(screen.queryByLabelText('Deployment output')).not.toBeInTheDocument()
  })
})
