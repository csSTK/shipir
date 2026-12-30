import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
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

const BASE = '/hosts/h1/managed-deployments/s1'
const deployment = {
  id: 's1',
  name: 'shop',
  status: 'RUNNING',
  source: 'FILE',
  lastDeployedAt: '2026-10-02T10:00:00Z',
  createdAt: '2026-10-01T10:00:00Z',
  yaml: 'services:\n  web:\n    image: nginx',
  envKeys: ['DB_PASSWORD'],
}
const versions = [
  { id: 'v3', source: 'MANUAL', commitSha: null, createdBy: 'ann', createdAt: '2026-10-03T10:00:00Z', current: false, deployed: false },
  { id: 'v2', source: 'MANUAL', commitSha: null, createdBy: 'ann', createdAt: '2026-10-02T10:00:00Z', current: true, deployed: true },
  { id: 'v1', source: 'GIT', commitSha: 'abcdef1234', createdBy: null, createdAt: '2026-10-01T10:00:00Z', current: false, deployed: true },
]

// Detail of each version; flags are relative to the baseline (newest deployed = v2).
const detail = (id: string, yaml: string, env: { key: string; changed: boolean }[], removedKeys: string[] = []) => ({
  ...versions.find((v) => v.id === id)!,
  yaml,
  baselineVersionId: 'v2',
  env,
  removedKeys,
})
const details: Record<string, unknown> = {
  v2: detail('v2', 'services:\n  web:\n    image: nginx:1', [{ key: 'KEEP', changed: false }, { key: 'GONE', changed: false }]),
  v3: detail('v3', 'services:\n  web:\n    image: nginx:2', [{ key: 'KEEP', changed: true }, { key: 'NEW', changed: true }], ['GONE']),
  v1: detail('v1', 'services:\n  web:\n    image: nginx:0', [{ key: 'KEEP', changed: false }], ['GONE']),
}

type Handler = (init?: { method?: string; body?: unknown }) => unknown
function serve(role: string, overrides: Record<string, Handler> = {}) {
  apiFetch.mockImplementation((path: string, init?: { method?: string; body?: unknown }) => {
    const key = `${init?.method ?? 'GET'} ${path}`
    if (overrides[key]) {
      const r = overrides[key](init)
      return r instanceof Error ? Promise.reject(r) : Promise.resolve(r)
    }
    if (path === '/auth/me') return Promise.resolve({ username: 'u', role, setupRequired: false })
    if (path === BASE) return Promise.resolve(deployment)
    const card = deploymentCardAnswer(path, BASE, versions)
    if (card) return Promise.resolve(card.body)
    const m = /\/versions\/([^/]+)$/.exec(path)
    if (m && details[m[1]]) return Promise.resolve(details[m[1]])
    return Promise.reject(new ApiError(404, 'x', 'NOT_FOUND'))
  })
}

function Where() {
  return <p data-testid="where">{useLocation().pathname}</p>
}

function renderPage(client = new QueryClient({ defaultOptions: { queries: { retry: false } } })) {
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={['/environments/h1/deployments/s1']}>
        <Routes>
          <Route path="/environments/:id/deployments/:deploymentId" element={<DeploymentDetailPage />} />
          <Route path="/environments/:id/deployments" element={<Where />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

async function deployButton() {
  const button = await screen.findByRole('button', { name: 'Deploy' })
  await waitFor(() => expect(button).toBeEnabled())
  return button
}

describe('DeploymentDetailPage', () => {
  it('shows status, content and versions with current and draft markers', async () => {
    serve('ADMIN')
    renderPage()
    expect(screen.getByRole('status', { name: 'Loading deployment' })).toBeInTheDocument()
    expect(await screen.findByRole('heading', { name: 'shop' })).toBeInTheDocument()
    expect(screen.getByText('Running')).toBeInTheDocument()
    expect(await screen.findByLabelText('Compose file')).toHaveDisplayValue(/image: nginx/)
    expect(screen.getByText('DB_PASSWORD')).toBeInTheDocument()
    const list = await screen.findByRole('list', { name: 'Versions' })
    const items = within(list).getAllByRole('listitem')
    expect(items).toHaveLength(3)
    expect(within(items[0]).getByText('Draft')).toBeInTheDocument()
    expect(within(items[1]).getByText('Current')).toBeInTheDocument()
    expect(within(items[2]).getByText('Git · abcdef1')).toBeInTheDocument()
  })

  it('offers the combined logs of the deployment to viewers too', async () => {
    serve('VIEWER')
    renderPage()
    expect(await screen.findByRole('heading', { name: 'Logs' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Show logs' })).toBeInTheDocument()
  })

  it('shows the webhook card to operators but not to viewers', async () => {
    serve('OPERATOR')
    renderPage()
    expect(await screen.findByRole('region', { name: 'Redeploy webhook' })).toBeInTheDocument()
    cleanup()
    apiFetch.mockClear()
    serve('VIEWER')
    renderPage()
    await screen.findByRole('heading', { name: 'shop' })
    expect(screen.queryByRole('region', { name: 'Redeploy webhook' })).not.toBeInTheDocument()
    expect(apiFetch).not.toHaveBeenCalledWith(`${BASE}/webhook`, expect.anything())
  })

  it('hides write controls and explains why for an operator with a view-only grant', async () => {
    serve('OPERATOR', { [`GET ${BASE}`]: () => ({ ...deployment, canOperate: false }) })
    renderPage()
    await screen.findByRole('list', { name: 'Versions' })
    expect(screen.getByText(/view-only access to this deployment/i)).toBeInTheDocument()
    for (const name of ['Deploy', 'Stop', 'Delete', 'Edit', 'Pull & update']) {
      expect(screen.queryByRole('button', { name })).not.toBeInTheDocument()
    }
    expect(screen.queryByRole('region', { name: 'Redeploy webhook' })).not.toBeInTheDocument()
  })

  it('keeps the write controls for an operator who may operate', async () => {
    serve('OPERATOR', { [`GET ${BASE}`]: () => ({ ...deployment, canOperate: true }) })
    renderPage()
    expect(await screen.findByRole('button', { name: 'Edit' })).toBeInTheDocument()
    expect(screen.queryByText(/view-only access/i)).not.toBeInTheDocument()
  })

  it('hides all write actions from viewers', async () => {
    serve('VIEWER')
    renderPage()
    await screen.findByRole('list', { name: 'Versions' })
    for (const name of ['Deploy', 'Stop', 'Delete']) {
      expect(screen.queryByRole('button', { name })).not.toBeInTheDocument()
    }
    expect(screen.queryByRole('button', { name: /Roll back/ })).not.toBeInTheDocument()
  })

  it('shows not found for an unknown deployment', async () => {
    serve('ADMIN', { [`GET ${BASE}`]: () => new ApiError(404, 'x', 'DEPLOYMENT_NOT_FOUND') })
    renderPage()
    expect(await screen.findByRole('heading', { name: 'Deployment not found' })).toBeInTheDocument()
  })

  it('shows the managed-via-Domains hint instead of the deployment when the server answers 403', async () => {
    serve('OPERATOR', { [`GET ${BASE}`]: () => new ApiError(403, 'Access denied', 'FORBIDDEN') })
    renderPage()
    expect(await screen.findByRole('heading', { name: 'Managed via Domains' })).toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent(/managed through Domains/)
    expect(screen.getByRole('link', { name: 'Open Domains' })).toHaveAttribute('href', '/environments/h1/domains')
    expect(screen.queryByRole('button', { name: 'Deploy' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Delete' })).not.toBeInTheDocument()
  })

  it('shows the hint to an admin but keeps the actions', async () => {
    serve('ADMIN', { [`GET ${BASE}`]: () => ({ ...deployment, systemManaged: true }) })
    renderPage()
    expect(await screen.findByRole('note')).toHaveTextContent(/managed through Domains/)
    expect(screen.getByRole('button', { name: 'Deploy' })).toBeInTheDocument()
  })

  it('shows an error with retry for other failures', async () => {
    serve('ADMIN', { [`GET ${BASE}`]: () => new ApiError(500, 'boom', 'INTERNAL') })
    renderPage()
    expect(await screen.findByRole('button', { name: 'Retry' })).toBeInTheDocument()
  })

  it('deploys and shows the started deployment', async () => {
    serve('OPERATOR', { [`POST ${BASE}/deploy`]: () => ({ runId: 'd-42', versionId: 'v3' }) })
    renderPage()
    fireEvent.click(await deployButton())
    fireEvent.click(within(await screen.findByRole('dialog', { name: 'Deploy changes' })).getByRole('button', { name: 'Deploy' }))
    expect(await screen.findByLabelText('Deployment output')).toBeInTheDocument()
    expect(screen.getByText('d-42')).toBeInTheDocument()
  })

  it('shows the draft diff against the running version before deploying', async () => {
    const deploy = vi.fn(() => ({ runId: 'd-1', versionId: 'v3' }))
    serve('OPERATOR', { [`POST ${BASE}/deploy`]: deploy })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Deploy changes' })
    expect(deploy).not.toHaveBeenCalled()
    expect(await within(dialog).findByTestId('diff-original')).toHaveTextContent('nginx:1')
    expect(within(dialog).getByTestId('diff-modified')).toHaveTextContent('nginx:2')
    const item = (tag: string) => within(dialog).getByText(tag).closest('li')
    expect(item('Added')).toHaveTextContent('NEW')
    expect(item('Changed')).toHaveTextContent('KEEP')
    expect(item('Removed')).toHaveTextContent('GONE')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    expect(deploy).not.toHaveBeenCalled()
  })

  it('shows the extra files to an ADMIN before deploying and deploys only after confirming', async () => {
    const deploy = vi.fn(() => ({ runId: 'd-9', versionId: 'v2' }))
    serve('ADMIN', {
      [`GET ${BASE}/versions`]: () => versions.slice(1),
      [`GET ${BASE}/files`]: () => [
        { path: 'conf', directory: true, size: 0, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false },
        { path: 'conf/extra.yaml', directory: false, size: 12, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false },
      ],
      [`POST ${BASE}/deploy`]: deploy,
    })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(deploy).not.toHaveBeenCalled()
    expect(await within(dialog).findByText('conf/extra.yaml')).toBeInTheDocument()
    expect(within(dialog).queryByText('conf')).not.toBeInTheDocument()
    expect(within(dialog).getByText(/Deploying approves/)).toBeInTheDocument()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Deploy' }))
    expect(await screen.findByText('d-9')).toBeInTheDocument()
  })

  it('warns an ADMIN when the file list is cut off and that links are not listed', async () => {
    const many = Array.from({ length: 5000 }, (_, i) => ({ path: `f${i}.yaml`, directory: false, size: 1, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false }))
    serve('ADMIN', { [`GET ${BASE}/versions`]: () => versions.slice(1), [`GET ${BASE}/files`]: () => many })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(await within(dialog).findByText(/list is cut off/)).toBeInTheDocument()
    expect(within(dialog).getByText(/Symbolic links are approved too/)).toBeInTheDocument()
  })

  it('does not show the cut-off warning for a short list', async () => {
    serve('ADMIN', { [`GET ${BASE}/versions`]: () => versions.slice(1), [`GET ${BASE}/files`]: () => [] })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    await within(dialog).findByText('No extra files in the deployment directory.')
    expect(within(dialog).queryByText(/list is cut off/)).not.toBeInTheDocument()
  })

  it('tells an ADMIN when there are no extra files', async () => {
    serve('ADMIN', { [`GET ${BASE}/versions`]: () => versions.slice(1), [`GET ${BASE}/files`]: () => [] })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(await within(dialog).findByText('No extra files in the deployment directory.')).toBeInTheDocument()
  })

  it('keeps the confirmation usable when the file list cannot be loaded', async () => {
    serve('ADMIN', {
      [`GET ${BASE}/versions`]: () => versions.slice(1),
      [`GET ${BASE}/files`]: () => new ApiError(500, 'boom', 'INTERNAL'),
      [`POST ${BASE}/deploy`]: () => ({ runId: 'd-10', versionId: 'v2' }),
    })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('Could not load the files')
    expect(within(dialog).getByRole('button', { name: 'Deploy' })).toBeEnabled()
  })

  it('deploys at once when nothing was deployed yet', async () => {
    serve('OPERATOR', { [`GET ${BASE}/versions`]: () => [versions[0]], [`POST ${BASE}/deploy`]: () => ({ runId: 'd-5', versionId: 'v3' }) })
    renderPage()
    fireEvent.click(await deployButton())
    expect(await screen.findByText('d-5')).toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('deploys at once when there is no draft', async () => {
    serve('OPERATOR', { [`GET ${BASE}/versions`]: () => versions.slice(1), [`POST ${BASE}/deploy`]: () => ({ runId: 'd-6', versionId: 'v2' }) })
    renderPage()
    fireEvent.click(await deployButton())
    expect(await screen.findByText('d-6')).toBeInTheDocument()
  })

  it('lets the user continue when the diff cannot be loaded', async () => {
    serve('OPERATOR', {
      [`GET ${BASE}/versions/v3`]: () => new ApiError(500, 'boom', 'INTERNAL'),
      [`POST ${BASE}/deploy`]: () => ({ runId: 'd-7', versionId: 'v3' }),
    })
    renderPage()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Deploy changes' })
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('You can still continue')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Deploy' }))
    expect(await screen.findByText('d-7')).toBeInTheDocument()
  })

  it('pulls and updates a deployed FILE deployment and shows the run', async () => {
    serve('OPERATOR', { [`POST ${BASE}/pull-update`]: () => ({ runId: 'pu-7', versionId: 'v4' }) })
    renderPage()
    const button = await screen.findByRole('button', { name: 'Pull & update' })
    await waitFor(() => expect(button).toBeEnabled())
    fireEvent.click(button)
    expect(await screen.findByLabelText('Deployment output')).toBeInTheDocument()
    expect(screen.getByText('pu-7')).toBeInTheDocument()
  })

  const extraFiles = () => [
    { path: 'conf/extra.yaml', directory: false, size: 12, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false },
  ]
  const gitDeployment = () => ({ ...deployment, source: 'GIT', git: { repoUrl: 'https://x/y.git', ref: 'main', composePath: 'compose.yaml', credentialId: null, lastCommitSha: null, autoUpdateEnabled: false, autoUpdateIntervalSeconds: 300, lastPolledAt: null, lastPollError: null } })

  it('shows an ADMIN the extra files before Pull & update and starts it only after confirming', async () => {
    const pullUpdate = vi.fn(() => ({ runId: 'pu-8', versionId: 'v4' }))
    serve('ADMIN', { [`GET ${BASE}/files`]: extraFiles, [`POST ${BASE}/pull-update`]: pullUpdate })
    renderPage()
    const button = await screen.findByRole('button', { name: 'Pull & update' })
    await waitFor(() => expect(button).toBeEnabled())
    fireEvent.click(button)
    const dialog = await screen.findByRole('dialog', { name: 'Review before updating' })
    expect(pullUpdate).not.toHaveBeenCalled()
    expect(await within(dialog).findByText('conf/extra.yaml')).toBeInTheDocument()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Pull & update' }))
    expect(await screen.findByText('pu-8')).toBeInTheDocument()
  })

  const SHA = 'a'.repeat(40)

  it('pulls first for an ADMIN, shows the pulled files and redeploys with the reviewed commit and hash', async () => {
    const pull = vi.fn(() => ({ commitSha: SHA, graphHash: 'h1' }))
    const redeploy = vi.fn(() => ({ runId: 'rd-8', versionId: 'v4' }))
    serve('ADMIN', {
      [`GET ${BASE}`]: gitDeployment, [`GET ${BASE}/files/staged`]: extraFiles,
      [`GET ${BASE}/files`]: () => [{ path: 'conf/live-only.yaml', directory: false, size: 1, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false }],
      [`POST ${BASE}/git/pull`]: pull, [`POST ${BASE}/git/redeploy`]: redeploy,
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Pull & redeploy' }))
    const dialog = await screen.findByRole('dialog', { name: 'Review before redeploying' })
    // the review shows the staged files of the pull, never the live directory
    expect(await within(dialog).findByText('conf/extra.yaml')).toBeInTheDocument()
    expect(within(dialog).queryByText('conf/live-only.yaml')).not.toBeInTheDocument()
    expect(pull).toHaveBeenCalledTimes(1)
    expect(redeploy).not.toHaveBeenCalled()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Pull & redeploy' }))
    expect(await screen.findByText('rd-8')).toBeInTheDocument()
    expect(redeploy).toHaveBeenCalledWith(expect.objectContaining({ method: 'POST', body: { commitSha: SHA, graphHash: 'h1' } }))
  })

  it('explains a changed review and pulls again when the files changed since the review', async () => {
    const pull = vi.fn(() => ({ commitSha: SHA, graphHash: 'h1' }))
    const redeploy = vi.fn(() => new ApiError(409, 'x', 'FILES_CHANGED_SINCE_REVIEW'))
    serve('ADMIN', {
      [`GET ${BASE}`]: gitDeployment, [`GET ${BASE}/files/staged`]: extraFiles,
      [`POST ${BASE}/git/pull`]: pull, [`POST ${BASE}/git/redeploy`]: redeploy,
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Pull & redeploy' }))
    const dialog = await screen.findByRole('dialog', { name: 'Review before redeploying' })
    await within(dialog).findByText('conf/extra.yaml')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Pull & redeploy' }))
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(/changed since you reviewed/i)
    await waitFor(() => expect(pull).toHaveBeenCalledTimes(2))
    expect(screen.queryByText('rd-8')).not.toBeInTheDocument()
  })

  it('lets an OPERATOR start Pull & redeploy without a review', async () => {
    const redeploy = vi.fn(() => ({ runId: 'rd-9', versionId: 'v4' }))
    serve('OPERATOR', { [`GET ${BASE}`]: gitDeployment, [`POST ${BASE}/git/redeploy`]: redeploy })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Pull & redeploy' }))
    expect(await screen.findByText('rd-9')).toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('shows an ADMIN the extra files in the rollback dialog', async () => {
    serve('ADMIN', { [`GET ${BASE}/files`]: extraFiles })
    renderPage()
    await screen.findByRole('list', { name: 'Versions' })
    fireEvent.click(screen.getByRole('button', { name: /Roll back to/ }))
    const dialog = screen.getByRole('dialog', { name: 'Roll back deployment' })
    expect(await within(dialog).findByText('conf/extra.yaml')).toBeInTheDocument()
  })

  it('keeps the saved confirmation when the refreshed detail changes the image auto-update settings', async () => {
    let current = { ...deployment, imageAutoUpdate: { enabled: false, windowStart: null, windowEnd: null, lastAttemptAt: null, lastResult: null } }
    serve('OPERATOR', {
      [`GET ${BASE}`]: () => current,
      [`PUT ${BASE}/image-auto-update`]: () => {
        current = { ...current, imageAutoUpdate: { ...current.imageAutoUpdate, enabled: true } }
        return current
      },
    })
    renderPage()
    const panel = await screen.findByRole('region', { name: 'Automatic image updates' })
    fireEvent.click(within(panel).getByRole('switch', { name: 'Automatic image updates' }))
    fireEvent.click(within(panel).getByRole('button', { name: 'Save' }))
    expect(await within(panel).findByRole('status')).toHaveTextContent('Saved')
    // The save invalidates the detail query; wait until the refreshed detail (enabled: true) has arrived.
    await waitFor(() => expect(apiFetch.mock.calls.filter(([path, init]) => path === BASE && !init).length).toBeGreaterThan(1))
    // Query again from the screen: a remounted panel is a new element, so the old reference would be stale.
    await waitFor(() => expect(screen.getByRole('switch', { name: 'Automatic image updates' })).toBeChecked())
    expect(within(screen.getByRole('region', { name: 'Automatic image updates' })).getByRole('status')).toHaveTextContent('Saved')
  })

  it('disables Pull & update until a version was deployed', async () => {
    serve('OPERATOR', { [`GET ${BASE}/versions`]: () => [versions[0]] })
    renderPage()
    expect(await screen.findByRole('button', { name: 'Pull & update' })).toBeDisabled()
  })

  const failVersions = () => new ApiError(500, 'boom', 'INTERNAL')

  async function versionsFailed() {
    await screen.findByText('Could not load the versions.', { exact: false })
  }

  it('asks for a plain confirmation before deploying when the versions could not be loaded', async () => {
    const deploy = vi.fn(() => ({ runId: 'd-11', versionId: 'v3' }))
    serve('OPERATOR', { [`GET ${BASE}/versions`]: failVersions, [`POST ${BASE}/deploy`]: deploy })
    renderPage()
    await versionsFailed()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(dialog).toHaveTextContent('version history could not be loaded, so no diff can be shown')
    expect(within(dialog).queryByTestId('diff-original')).not.toBeInTheDocument()
    expect(deploy).not.toHaveBeenCalled()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Deploy' }))
    expect(await screen.findByText('d-11')).toBeInTheDocument()
  })

  it('tells an ADMIN that no diff can be shown and still shows the extra files', async () => {
    serve('ADMIN', { [`GET ${BASE}/versions`]: failVersions, [`GET ${BASE}/files`]: extraFiles })
    renderPage()
    await versionsFailed()
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(dialog).toHaveTextContent('no diff can be shown')
    expect(await within(dialog).findByText('conf/extra.yaml')).toBeInTheDocument()
  })

  it('keeps Pull & update usable when the versions could not be loaded', async () => {
    serve('OPERATOR', { [`GET ${BASE}/versions`]: failVersions, [`POST ${BASE}/pull-update`]: () => ({ runId: 'pu-9', versionId: 'v4' }) })
    renderPage()
    await versionsFailed()
    const button = screen.getByRole('button', { name: 'Pull & update' })
    expect(button).toBeEnabled()
    expect(button).not.toHaveAttribute('title', 'Deploy once first')
    fireEvent.click(button)
    expect(await screen.findByText('pu-9')).toBeInTheDocument()
  })

  it('does not claim the deployment was never deployed while the versions load', async () => {
    serve('OPERATOR', { [`GET ${BASE}/versions`]: () => new Promise(() => {}) })
    renderPage()
    const button = await screen.findByRole('button', { name: 'Pull & update' })
    expect(button).toBeDisabled()
    expect(button).not.toHaveAttribute('title', 'Deploy once first')
    expect(screen.getByRole('button', { name: 'Deploy' })).toBeDisabled()
  })

  it('still shows the diff when only a refresh of the versions fails', async () => {
    let fail = false
    serve('OPERATOR', { [`GET ${BASE}/versions`]: () => (fail ? failVersions() : versions) })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    renderPage(client)
    await screen.findByRole('list', { name: 'Versions' })
    fail = true
    await act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] }))
    await versionsFailed()
    fireEvent.click(await deployButton())
    expect(await screen.findByRole('dialog', { name: 'Deploy changes' })).toBeInTheDocument()
  })

  // Loads the versions once, then lets every refetch fail: the page keeps the cached list next to the error.
  async function renderWithStaleVersions(cached: typeof versions, overrides: Record<string, Handler> = {}) {
    let fail = false
    serve('OPERATOR', { [`GET ${BASE}/versions`]: () => (fail ? failVersions() : cached), ...overrides })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    renderPage(client)
    await screen.findByRole('list', { name: 'Versions' })
    fail = true
    await act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] }))
    await versionsFailed()
  }

  it('asks before deploying when a refresh failed and the cached list has no draft', async () => {
    const deploy = vi.fn(() => ({ runId: 'd-12', versionId: 'v3' }))
    await renderWithStaleVersions(versions.slice(1), { [`POST ${BASE}/deploy`]: deploy })
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(dialog).toHaveTextContent('no diff can be shown')
    expect(deploy).not.toHaveBeenCalled()
  })

  it('does not claim never deployed when a refresh failed and the cached list has only a draft', async () => {
    await renderWithStaleVersions([versions[0]])
    const button = screen.getByRole('button', { name: 'Pull & update' })
    expect(button).toBeEnabled()
    expect(button).not.toHaveAttribute('title', 'Deploy once first')
  })

  it('asks without a diff when a refresh failed and there is no cached deployed version to compare with', async () => {
    const deploy = vi.fn(() => ({ runId: 'd-13', versionId: 'v3' }))
    await renderWithStaleVersions([versions[0]], { [`POST ${BASE}/deploy`]: deploy })
    fireEvent.click(await deployButton())
    const dialog = await screen.findByRole('dialog', { name: 'Review before deploying' })
    expect(dialog).toHaveTextContent('no diff can be shown')
    expect(within(dialog).queryByTestId('diff-original')).not.toBeInTheDocument()
    expect(deploy).not.toHaveBeenCalled()
  })

  it('hides Pull & update from viewers and for Git deployments', async () => {
    serve('VIEWER')
    renderPage()
    await screen.findByRole('heading', { name: 'shop' })
    expect(screen.queryByRole('button', { name: 'Pull & update' })).not.toBeInTheDocument()
    cleanup()
    serve('OPERATOR', { [`GET ${BASE}`]: () => ({ ...deployment, source: 'GIT', git: { repoUrl: 'https://x/y.git', ref: 'main', composePath: 'compose.yaml', credentialId: null, lastCommitSha: null, autoUpdateEnabled: false, autoUpdateIntervalSeconds: 300, lastPolledAt: null, lastPollError: null } }) })
    renderPage()
    await screen.findByRole('button', { name: 'Pull & redeploy' })
    expect(screen.queryByRole('button', { name: 'Pull & update' })).not.toBeInTheDocument()
  })

  it('maps NOT_DEPLOYED to a message', async () => {
    serve('OPERATOR', { [`POST ${BASE}/pull-update`]: () => new ApiError(400, 'x', 'NOT_DEPLOYED') })
    renderPage()
    const button = await screen.findByRole('button', { name: 'Pull & update' })
    await waitFor(() => expect(button).toBeEnabled())
    fireEvent.click(button)
    expect(await screen.findByRole('alert')).toHaveTextContent('Deploy this deployment once')
  })

  it('maps DEPLOYMENT_IN_PROGRESS to a message', async () => {
    serve('OPERATOR', { [`POST ${BASE}/deploy`]: () => new ApiError(409, 'busy', 'DEPLOYMENT_IN_PROGRESS') })
    renderPage()
    fireEvent.click(await deployButton())
    fireEvent.click(within(await screen.findByRole('dialog', { name: 'Deploy changes' })).getByRole('button', { name: 'Deploy' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('already in progress')
  })

  it('offers rollback only for deployed, non-current versions and confirms first', async () => {
    const rollback = vi.fn(() => ({ runId: 'd-9', versionId: 'v1' }))
    serve('ADMIN', { [`POST ${BASE}/versions/v1/rollback`]: rollback })
    renderPage()
    await screen.findByRole('list', { name: 'Versions' })
    expect(screen.getAllByRole('button', { name: /Roll back to/ })).toHaveLength(1)
    fireEvent.click(screen.getByRole('button', { name: /Roll back to/ }))
    expect(rollback).not.toHaveBeenCalled()
    const dialog = screen.getByRole('dialog', { name: 'Roll back deployment' })
    expect(await within(dialog).findByTestId('diff-original')).toHaveTextContent('nginx:1')
    expect(within(dialog).getByTestId('diff-modified')).toHaveTextContent('nginx:0')
    expect(within(dialog).getByText('Removed').closest('li')).toHaveTextContent('GONE')
    expect(within(dialog).queryByText('Added')).not.toBeInTheDocument()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Roll back' }))
    expect(await screen.findByLabelText('Deployment output')).toBeInTheDocument()
    expect(rollback).toHaveBeenCalled()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('stops after confirmation', async () => {
    const stop = vi.fn(() => ({ ...deployment, status: 'STOPPED' }))
    serve('ADMIN', { [`POST ${BASE}/stop`]: stop })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Stop' }))
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Stop' }))
    await waitFor(() => expect(stop).toHaveBeenCalled())
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('deletes after confirmation and returns to the list', async () => {
    serve('ADMIN', { [`DELETE ${BASE}`]: () => undefined })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }))
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Delete' }))
    await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/environments/h1/deployments'))
  })

  it('keeps the dialog open with a message when compose down fails', async () => {
    serve('ADMIN', { [`DELETE ${BASE}`]: () => new ApiError(502, 'x', 'COMPOSE_DOWN_FAILED') })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }))
    const dialog = screen.getByRole('dialog')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Delete' }))
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('not deleted')
  })

  it('closes dialogs with Escape', async () => {
    serve('ADMIN')
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }))
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  describe('editing', () => {
    const putKey = `PUT ${BASE}`
    const envKey = `GET ${BASE}/env`

    async function startEdit() {
      renderPage()
      fireEvent.click(await screen.findByRole('button', { name: 'Edit' }))
    }

    it('saves a changed Compose file and keeps stored variables (env null)', async () => {
      const put = vi.fn(() => deployment)
      serve('OPERATOR', { [putKey]: put })
      await startEdit()
      fireEvent.change(await screen.findByLabelText('Compose file'), { target: { value: 'services: {}' } })
      fireEvent.click(screen.getByRole('button', { name: 'Save' }))
      // The edit-pause hint is also a status region while the save is pending, so wait for the saved text itself.
      expect((await screen.findByText(/Saved as a draft/)).closest('[role="status"]')).not.toBeNull()
      expect(apiFetch).toHaveBeenCalledWith(BASE, { method: 'PUT', body: { yaml: 'services: {}', env: null } })
    })

    it('blocks Deploy while the content panel has unsaved edits and re-enables it after cancel', async () => {
      serve('OPERATOR')
      await startEdit()
      const deployBtn = screen.getByRole('button', { name: 'Deploy' })
      await waitFor(() => expect(deployBtn).toBeDisabled())
      expect(deployBtn).toHaveAttribute('title', 'Save or cancel your edits first.')
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(deployBtn).toBeEnabled())
    })

    it('shows a visible hint while editing and removes it after cancel', async () => {
      serve('OPERATOR')
      await startEdit()
      expect(await screen.findByText(/Deploy and pull actions are paused/)).toBeVisible()
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(screen.queryByText(/Deploy and pull actions are paused/)).not.toBeInTheDocument())
    })

    it('announces the edit-pause hint through a live status region', async () => {
      serve('OPERATOR')
      await startEdit()
      const region = (await screen.findByText(/Deploy and pull actions are paused/)).closest('[role="status"]')!
      expect(region).not.toBeNull()
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(region).toBeEmptyDOMElement())
    })

    it('blocks Pull & update while editing', async () => {
      serve('OPERATOR')
      await startEdit()
      const btn = screen.getByRole('button', { name: 'Pull & update' })
      expect(btn).toHaveAttribute('title', 'Save or cancel your edits first.')
      await waitFor(() => expect(btn).toBeDisabled())
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(btn).toBeEnabled())
    })

    it('blocks Pull & redeploy while editing a Git deployment', async () => {
      serve('OPERATOR', { [`GET ${BASE}`]: () => ({ ...deployment, source: 'GIT' }) })
      await startEdit()
      const btn = screen.getByRole('button', { name: 'Pull & redeploy' })
      await waitFor(() => expect(btn).toBeDisabled())
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(btn).toBeEnabled())
    })

    it('loads values on request, masks them and sends the edited list', async () => {
      const put = vi.fn(() => deployment)
      serve('ADMIN', { [putKey]: put, [envKey]: () => ({ entries: [{ key: 'DB_PASSWORD', value: 's3cret' }] }) })
      await startEdit()
      fireEvent.click(screen.getByRole('button', { name: 'Edit variables' }))
      const value = await screen.findByLabelText('Variable 1 value')
      expect(value).toHaveAttribute('type', 'password')
      fireEvent.click(screen.getByRole('button', { name: 'Show values' }))
      expect(value).toHaveAttribute('type', 'text')
      fireEvent.change(value, { target: { value: 'new' } })
      fireEvent.click(screen.getByRole('button', { name: 'Save' }))
      await waitFor(() =>
        expect(apiFetch).toHaveBeenCalledWith(BASE, {
          method: 'PUT',
          body: { yaml: deployment.yaml, env: [{ key: 'DB_PASSWORD', value: 'new' }] },
        }),
      )
    })

    it('shows INVALID_COMPOSE details inline and stays in edit mode', async () => {
      serve('OPERATOR', { [putKey]: () => new ApiError(400, 'bad', 'INVALID_COMPOSE', undefined, ['services.web: image required']) })
      await startEdit()
      fireEvent.click(screen.getByRole('button', { name: 'Save' }))
      const alert = await screen.findByRole('alert')
      expect(alert).toHaveTextContent('The Compose file is not valid.')
      expect(alert).toHaveTextContent('services.web: image required')
      expect(screen.getByRole('button', { name: 'Save' })).toBeInTheDocument()
    })

    it('blocks saving while a variable name is invalid', async () => {
      serve('OPERATOR', { [envKey]: () => ({ entries: [{ key: '1bad', value: 'x' }] }) })
      await startEdit()
      fireEvent.click(screen.getByRole('button', { name: 'Edit variables' }))
      await screen.findByLabelText('Variable 1 name')
      fireEvent.click(screen.getByRole('button', { name: 'Save' }))
      expect(await screen.findAllByRole('alert')).not.toHaveLength(0)
      expect(apiFetch).not.toHaveBeenCalledWith(BASE, expect.objectContaining({ method: 'PUT' }))
    })

    it('does not offer Edit to viewers', async () => {
      serve('VIEWER')
      renderPage()
      await screen.findByRole('heading', { name: 'shop' })
      expect(screen.queryByRole('button', { name: 'Edit' })).not.toBeInTheDocument()
    })
  })

  it('shows the vulnerability badge of the deployment next to its status', async () => {
    serve('ADMIN')
    const base = apiFetch.getMockImplementation()!
    apiFetch.mockImplementation((path: string, init?: { method?: string; body?: unknown }) => {
      if (path === '/hosts') return Promise.resolve([{ id: 'h1', vulnerabilityScanEnabled: true }])
      if (path === '/hosts/h1/vulnerabilities/summary') {
        return Promise.resolve({
          scanEnabled: true,
          containers: [],
          images: [],
          deployments: [{ deploymentId: 's1', name: 'shop', status: 'OK', counts: { critical: 2, high: 0, medium: 0, low: 0, unknown: 0 } }],
        })
      }
      return base(path, init)
    })
    renderPage()
    expect(await screen.findByRole('link', { name: 'Critical 2, 2 vulnerabilities in shop, open the vulnerability report' })).toHaveAttribute('href', '/environments/h1/vulnerabilities?deployment=s1')
  })
})

describe('DeploymentDetailPage after a failed background refetch', () => {
  const NOTICE = /could not refresh/i
  let failure: ApiError | null = null

  async function setup(role = 'OPERATOR') {
    failure = null
    serve(role, {
      [`GET ${BASE}`]: () => failure ?? deployment,
      [`POST ${BASE}/deploy`]: () => ({ runId: 'd-42', versionId: 'v3' }),
    })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    renderPage(client)
    await screen.findByRole('heading', { name: 'shop' })
    return () => act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] }))
  }

  it('keeps the typed draft and shows a notice that Retry clears', async () => {
    const refetch = await setup()
    fireEvent.click(await screen.findByRole('button', { name: 'Edit' }))
    const editor = await screen.findByLabelText('Compose file')
    fireEvent.change(editor, { target: { value: 'services: {typed: 1}' } })
    editor.focus()

    failure = new ApiError(502, 'bad gateway')
    await refetch()

    expect(await screen.findByText(NOTICE)).toBeInTheDocument()
    expect(screen.getByLabelText('Compose file')).toBe(editor)
    expect(editor).toHaveValue('services: {typed: 1}')
    expect(editor).toHaveFocus()

    failure = null
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    await waitFor(() => expect(screen.queryByText(NOTICE)).not.toBeInTheDocument())
    expect(editor).toBeInTheDocument()
    expect(editor).toHaveValue('services: {typed: 1}')
  })

  it('keeps running deploy output mounted', async () => {
    const refetch = await setup()
    fireEvent.click(await deployButton())
    fireEvent.click(within(await screen.findByRole('dialog', { name: 'Deploy changes' })).getByRole('button', { name: 'Deploy' }))
    const output = await screen.findByLabelText('Deployment output')

    failure = new ApiError(502, 'bad gateway')
    await refetch()

    expect(await screen.findByText(NOTICE)).toBeInTheDocument()
    expect(screen.getByLabelText('Deployment output')).toBe(output)
  })

  it('replaces the page when the deployment is gone', async () => {
    const refetch = await setup()
    failure = new ApiError(404, 'x', 'DEPLOYMENT_NOT_FOUND')
    await refetch()
    expect(await screen.findByRole('heading', { name: 'Deployment not found' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Deploy' })).not.toBeInTheDocument()
  })

  it('replaces the page when access is revoked', async () => {
    const refetch = await setup()
    failure = new ApiError(403, 'Access denied', 'FORBIDDEN')
    await refetch()
    await waitFor(() => expect(screen.queryByLabelText('Compose file')).not.toBeInTheDocument())
    expect(screen.queryByRole('button', { name: 'Deploy' })).not.toBeInTheDocument()
  })

  it('shows the saved text, and edits from it, when the refetch after a save fails', async () => {
    let saved = false
    serve('OPERATOR', {
      [`GET ${BASE}`]: () => (saved ? new ApiError(502, 'bad gateway') : deployment),
      [`PUT ${BASE}`]: () => {
        saved = true
        return { ...deployment, canOperate: true, profiles: [], yaml: 'services: {saved: 1}' }
      },
    })
    renderPage()
    fireEvent.click(await screen.findByRole('button', { name: 'Edit' }))
    fireEvent.change(await screen.findByLabelText('Compose file'), { target: { value: 'services: {saved: 1}' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    expect(await screen.findByText(NOTICE)).toBeInTheDocument()
    expect(screen.getByLabelText('Compose file')).toHaveValue('services: {saved: 1}')
    fireEvent.click(screen.getByRole('button', { name: 'Edit' }))
    expect(screen.getByLabelText('Compose file')).toHaveValue('services: {saved: 1}')
  })
})
