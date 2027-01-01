import { keepPreviousData, QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { describeResourceError } from './format.ts'
import { PruneDialog } from './PruneDialog.tsx'

const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

afterEach(() => {
  cleanup()
  apiFetch.mockReset()
})

const group = (count: number, sizeBytes = 0) => ({ count, sizeBytes, items: [] })
const preview = {
  containers: group(2),
  images: group(3, 3 * 1024 ** 2),
  volumes: group(1),
  networks: group(4),
  managedVolumesExcluded: 2,
}
const counts = (removed: number) => ({ removed, skipped: 0, timedOut: 0, reclaimedBytes: 0 })
const result = {
  containers: counts(2),
  images: { removed: 3, skipped: 1, timedOut: 0, reclaimedBytes: 3 * 1024 ** 2 },
  volumes: counts(0),
  networks: counts(4),
  reclaimedBytes: 3 * 1024 ** 2,
}

function setup(post: () => Promise<unknown> = () => Promise.resolve(result)) {
  apiFetch.mockImplementation((_path: string, init?: { method?: string }) =>
    init?.method === 'POST' ? post() : Promise.resolve(preview),
  )
  render(
    <QueryClientProvider client={new QueryClient()}>
      <PruneDialog hostId="h1" onClose={() => {}} />
    </QueryClientProvider>,
  )
}

const postCall = () => apiFetch.mock.calls.find((c) => (c[1] as { method?: string } | undefined)?.method === 'POST')

describe('PruneDialog', () => {
  it('shows the preview and sends the selected options', async () => {
    setup()
    const pv = await screen.findByLabelText('Preview')
    expect(pv).toHaveTextContent('3 images (3 MiB)')
    expect(pv).toHaveTextContent('4 networks')
    expect(pv).not.toHaveTextContent('volumes')
    fireEvent.click(screen.getByLabelText('Unused volumes'))
    expect(await screen.findByText(/2 volumes of managed deployments are kept/)).toBeInTheDocument()
    fireEvent.change(screen.getByLabelText('Images'), { target: { value: 'UNUSED' } })
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/prune/preview?images=UNUSED&includeManagedVolumes=false'))
    fireEvent.click(await screen.findByRole('button', { name: 'Clean up' }))
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('3 images removed, 1 skipped'))
    expect(postCall()).toEqual([
      '/hosts/h1/prune',
      { method: 'POST', body: { containers: true, images: 'UNUSED', volumes: true, networks: true, includeManagedVolumes: false } },
    ])
  })

  it('shows how many items did not finish in time next to the category', async () => {
    setup(() => Promise.resolve({ ...result, containers: { ...counts(2), timedOut: 2 } }))
    await screen.findByLabelText('Preview')
    fireEvent.click(await screen.findByRole('button', { name: 'Clean up' }))
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('2 containers removed'))
    expect(screen.getByText('2 did not finish in time; Docker may still remove them')).toBeInTheDocument()
  })

  it('shows no timed-out text when every item finished in time', async () => {
    setup()
    await screen.findByLabelText('Preview')
    fireEvent.click(await screen.findByRole('button', { name: 'Clean up' }))
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('3 images removed, 1 skipped'))
    expect(screen.queryByText(/did not finish in time/)).not.toBeInTheDocument()
  })

  it('disables the action when nothing is selected', async () => {
    setup()
    await screen.findByLabelText('Preview')
    fireEvent.click(screen.getByLabelText('Stopped containers'))
    fireEvent.click(screen.getByLabelText('Unused networks'))
    fireEvent.change(screen.getByLabelText('Images'), { target: { value: 'NONE' } })
    expect(screen.getByRole('button', { name: 'Clean up' })).toBeDisabled()
  })

  it('shows a 403 inline', async () => {
    setup(() => Promise.reject(new ApiError(403, '{"code":"FORBIDDEN"}', 'FORBIDDEN')))
    await screen.findByLabelText('Preview')
    fireEvent.click(screen.getByRole('button', { name: 'Clean up' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('You are not allowed to clean up this environment.')
  })

  const renderDialog = (client = new QueryClient()) =>
    render(
      <QueryClientProvider client={client}>
        <PruneDialog hostId="h1" onClose={() => {}} />
      </QueryClientProvider>,
    )
  const cleanUp = () => screen.getByRole('button', { name: 'Clean up' })

  it('blocks the cleanup when the preview failed and enables it after a successful retry', async () => {
    apiFetch.mockRejectedValueOnce(new ApiError(500, '{}')).mockResolvedValue(preview)
    renderDialog()
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('The preview could not be loaded.')
    expect(alert).not.toHaveTextContent('cleanup failed')
    expect(cleanUp()).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    expect(await screen.findByLabelText('Preview')).toHaveTextContent('4 networks')
    expect(apiFetch).toHaveBeenCalledTimes(2)
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(cleanUp()).toBeEnabled()
  })

  it('names the reason when the environment cannot be reached for the preview', async () => {
    apiFetch.mockRejectedValue(new ApiError(502, '{"code":"UNREACHABLE"}', 'UNREACHABLE'))
    renderDialog()
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('The preview could not be loaded.')
    expect(alert).toHaveTextContent(describeResourceError(new ApiError(502, '', 'UNREACHABLE')))
  })

  it('blocks the cleanup while older preview data stands in for the changed options', async () => {
    apiFetch.mockImplementation((path: string) =>
      path.includes('images=DANGLING') ? Promise.resolve(preview) : new Promise(() => {}),
    )
    renderDialog(new QueryClient({ defaultOptions: { queries: { placeholderData: keepPreviousData } } }))
    await screen.findByLabelText('Preview')
    expect(cleanUp()).toBeEnabled()
    fireEvent.change(screen.getByLabelText('Images'), { target: { value: 'UNUSED' } })
    expect(screen.getByLabelText('Preview')).toBeInTheDocument()
    expect(cleanUp()).toBeDisabled()
  })

  it('announces that the preview is calculating and then loaded in one lasting status region', async () => {
    apiFetch.mockResolvedValue(preview)
    renderDialog()
    const status = screen.getByRole('status')
    expect(status).toHaveTextContent('Calculating preview…')
    expect(screen.getAllByText('Calculating preview…')).toHaveLength(1)
    await waitFor(() => expect(status).toHaveTextContent('Preview loaded.'))
    expect(status).toBeInTheDocument()
    expect(document.activeElement).not.toBe(screen.getByRole('group', { name: 'Preview' }))
  })

  const retry = () => {
    const button = screen.getByRole('button', { name: 'Retry' })
    button.focus()
    fireEvent.click(button)
  }

  it('moves focus to the preview when a retry succeeds', async () => {
    apiFetch.mockRejectedValueOnce(new ApiError(500, '{}')).mockResolvedValue(preview)
    renderDialog()
    await screen.findByRole('alert')
    retry()
    const loaded = await screen.findByRole('group', { name: 'Preview' })
    await waitFor(() => expect(document.activeElement).toBe(loaded))
  })

  it('moves focus back to Retry when a retry fails again', async () => {
    let fail = () => {}
    apiFetch
      .mockRejectedValueOnce(new ApiError(500, '{}'))
      .mockImplementation(() =>
        new Promise<void>((resolve) => (fail = resolve)).then(() => Promise.reject(new ApiError(500, '{}'))),
      )
    renderDialog()
    await screen.findByRole('alert')
    retry()
    // The failed block is gone while the retry runs, and the focused button with it.
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
    fail()
    await screen.findByRole('alert')
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Retry' })))
  })

  it('leaves focus on the option when the options change', async () => {
    apiFetch.mockRejectedValueOnce(new ApiError(500, '{}')).mockResolvedValue(preview)
    renderDialog()
    await screen.findByRole('alert')
    const images = screen.getByLabelText('Images')
    images.focus()
    fireEvent.change(images, { target: { value: 'UNUSED' } })
    await screen.findByRole('group', { name: 'Preview' })
    expect(document.activeElement).toBe(images)
  })
})
