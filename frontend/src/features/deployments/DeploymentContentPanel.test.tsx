import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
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
  return { queryClient, rerenderWith: (next: ManagedDeploymentDetail) => view.rerender(panel(next, queryClient)) }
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
});

describe('DeploymentContentPanel saved-as-draft message', () => {
  const message = 'Saved as a draft. Deploy to apply the changes.'
  const version = (id: string, deployed: boolean) => ({
    id,
    source: 'MANUAL',
    commitSha: null,
    createdBy: 'ann',
    createdAt: 'x',
    current: deployed,
    deployed,
  })
  const draft = version('v3', false)
  const deployed = version('v2', true)
  const deployedLater = '2026-12-30T10:00:00Z'

  /** The versions endpoint and the save's PUT. The PUT answers only when the test calls `settle`. */
  function serve(initial: unknown[] | 'fail') {
    const server: { versions: unknown[] | 'fail'; answer: null | (() => void) } = { versions: initial, answer: null }
    apiFetch.mockImplementation((path: string, init?: { method?: string }) => {
      if (path === `${BASE}/versions`) {
        return server.versions === 'fail' ? Promise.reject(new Error('down')) : Promise.resolve(server.versions)
      }
      if (path === BASE && init?.method === 'PUT') {
        return new Promise((resolve) => {
          server.answer = () => resolve({})
        })
      }
      return Promise.reject(new Error(`unmocked ${path}`))
    })
    return server
  }

  /** Answers the save's PUT once the mutation has sent it (mutations start asynchronously). */
  async function settle(server: { answer: null | (() => void) }) {
    await waitFor(() => expect(server.answer).not.toBeNull())
    const answer = server.answer
    server.answer = null
    answer?.()
  }

  /** Opens the editor and saves a draft; the Monaco field loads asynchronously, so it is awaited. */
  async function editAndSave() {
    fireEvent.click(screen.getByRole('button', { name: 'Edit' }))
    const field = await screen.findByLabelText('Compose file', { selector: 'textarea' })
    fireEvent.change(field, { target: { value: 'services: {}\n' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
  }

  async function refetchVersions(queryClient: QueryClient) {
    await act(async () => {
      await queryClient.invalidateQueries()
      // let the subscribed panel render the refetched list
      await new Promise((resolve) => setTimeout(resolve, 0))
    })
  }

  it('the message stays after Pull & update, which deploys the latest deployed version, while the draft is still newest', async () => {
    const server = serve([deployed])
    const { queryClient, rerenderWith } = renderPanel(deployment('FILE'))
    await editAndSave()
    server.versions = [draft, deployed]
    await settle(server)
    await screen.findByText(message)

    rerenderWith(deployment('FILE', { status: 'RUNNING', lastDeployedAt: deployedLater }))
    await refetchVersions(queryClient)
    expect(screen.getByText(message)).toBeTruthy()
  })

  it('a deploy that finishes while the save is pending does not hide the message', async () => {
    const server = serve([deployed])
    const { rerenderWith } = renderPanel(deployment('FILE'))
    await editAndSave()
    server.versions = [draft, deployed]
    rerenderWith(deployment('FILE', { status: 'RUNNING', lastDeployedAt: deployedLater }))
    await settle(server)
    await screen.findByText(message)
  })

  it('the message is gone once a deploy has applied the draft, and returns on the next save', async () => {
    const server = serve([deployed])
    const { queryClient, rerenderWith } = renderPanel(deployment('FILE'))
    await editAndSave()
    server.versions = [draft, deployed]
    await settle(server)
    await screen.findByText(message)

    server.versions = [version('v3', true), deployed]
    rerenderWith(deployment('FILE', { status: 'RUNNING', lastDeployedAt: deployedLater }))
    await refetchVersions(queryClient)
    await waitFor(() => expect(screen.queryByText(message)).toBeNull())

    server.versions = [draft, version('v3', true), deployed]
    await editAndSave()
    await settle(server)
    await screen.findByText(message)
  })

  it('an undeployed row below a deployed newest version is an old draft and shows no message', async () => {
    const server = serve([deployed, draft, deployed])
    renderPanel(deployment('FILE'))
    await editAndSave()
    await settle(server)
    await screen.findByRole('button', { name: 'Edit' })
    expect(screen.queryByText(message)).toBeNull()
  })

  it('a failed versions request keeps the message after a save', async () => {
    const server = serve('fail')
    renderPanel(deployment('FILE'))
    await editAndSave()
    await settle(server)
    await screen.findByText(message)
  })
})
