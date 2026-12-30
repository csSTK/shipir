import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { DeploymentContentPanel } from './DeploymentContentPanel.tsx'
import type { ManagedDeploymentDetail } from './api.ts'

const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

afterEach(() => {
  cleanup()
  apiFetch.mockReset()
})

const BASE = '/hosts/h1/managed-deployments/d1'

function deployment(source: 'FILE' | 'GIT', overrides: Partial<ManagedDeploymentDetail> = {}): ManagedDeploymentDetail {
  return {
    id: 'd1',
    name: 'shop',
    status: 'STOPPED',
    source,
    lastDeployedAt: null,
    createdAt: 'x',
    canOperate: true,
    yaml: 'services:\n  web:\n    image: nginx\n',
    git: null,
    imageAutoUpdate: null,
    envKeys: [],
    profiles: [],
    ...overrides,
  }
}

function panel(detail: ManagedDeploymentDetail, queryClient: QueryClient) {
  return (
    <QueryClientProvider client={queryClient}>
      <DeploymentContentPanel deployment={detail} hostId="h1" canWrite />
    </QueryClientProvider>
  )
}

function renderPanel(detail: ManagedDeploymentDetail) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const view = render(panel(detail, queryClient))
  return { rerenderWith: (next: ManagedDeploymentDetail) => view.rerender(panel(next, queryClient)) }
}

describe('DeploymentContentPanel saving', () => {
  it('saving the env of a Git deployment sends no YAML, even when a newer commit changed it meanwhile', async () => {
    const stored = deployment('GIT', { status: 'RUNNING', envKeys: ['API_KEY'] })
    apiFetch.mockImplementation((path: string, init?: { method?: string }) => {
      if (path === `${BASE}/env`) return Promise.resolve({ entries: [{ key: 'API_KEY', value: 'old' }] })
      if (path === BASE && init?.method === 'PUT') return Promise.resolve({})
      return Promise.reject(new Error(`unmocked ${path}`))
    })
    const { rerenderWith } = renderPanel(stored)

    fireEvent.click(screen.getByRole('button', { name: 'Edit' }))
    fireEvent.click(screen.getByRole('button', { name: 'Edit variables' }))
    const value = await screen.findByPlaceholderText('value')
    fireEvent.change(value, { target: { value: 'new' } })

    // A newer commit with a changed compose file arrives while the user edits the values.
    rerenderWith({ ...stored, yaml: 'services:\n  web:\n    image: nginx:2\n' })

    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() =>
      expect(apiFetch).toHaveBeenCalledWith(BASE, {
        method: 'PUT',
        body: { yaml: null, env: [{ key: 'API_KEY', value: 'new' }] },
      }),
    )
  })

  it('saving a FILE deployment still sends its YAML', async () => {
    apiFetch.mockResolvedValue({})
    renderPanel(deployment('FILE'))
    fireEvent.click(screen.getByRole('button', { name: 'Edit' }))
    fireEvent.change(screen.getByLabelText('Compose file', { selector: 'textarea' }), { target: { value: 'services: {}\n' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith(BASE, { method: 'PUT', body: { yaml: 'services: {}\n', env: null } }))
  })
})
