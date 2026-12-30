import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { ContainerDetailsPage } from './details/ContainerDetailsPage.tsx'
import { ContainerResourcesDialog } from './ContainerResourcesDialog.tsx'
import { CreateContainerDialog } from './CreateContainerDialog.tsx'
import { sample } from './containerFixture.ts'

let role = 'OPERATOR'
const apiFetch = vi.fn()
vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))
vi.mock('../../shared/realtime/stomp.ts', () => ({ subscribeToTopic: () => () => {} }))

afterEach(() => {
  cleanup()
  apiFetch.mockReset()
})

const call = (method: string) => apiFetch.mock.calls.find((c) => (c[1] as { method?: string } | undefined)?.method === method)
const wrap = (ui: React.ReactNode) => render(<QueryClientProvider client={new QueryClient()}>{ui}</QueryClientProvider>)

describe('CreateContainerDialog in edit mode', () => {
  it('prefills from inspect, asks for confirmation and only then recreates with the old name', async () => {
    apiFetch.mockResolvedValue({ id: 'c2', name: 'web' })
    const onDone = vi.fn()
    wrap(<CreateContainerDialog hostId="h1" isAdmin mode="edit" source={sample} onClose={() => {}} onDone={onDone} />)
    expect(screen.getByRole('heading', { name: 'Edit container' })).toBeInTheDocument()
    expect(screen.getByLabelText('Image')).toHaveValue('nginx:1')
    expect(screen.getByLabelText('Name')).toBeDisabled()
    expect(screen.getByLabelText('Command (optional)')).toHaveValue('nginx -g "daemon off;"')
    expect(screen.queryByText(/Leave this empty to keep/)).toBeNull()
    fireEvent.change(screen.getByLabelText('Image'), { target: { value: 'nginx:2' } })
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    expect(screen.getByText(/will be recreated/)).toBeInTheDocument()
    expect(call('POST')).toBeUndefined()
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    await waitFor(() => expect(onDone).toHaveBeenCalledWith('c2'))
    expect(call('POST')![0]).toBe('/hosts/h1/containers/c1/recreate')
    const body = (call('POST')![1] as { body: Record<string, unknown> }).body
    expect(body).toMatchObject({ image: 'nginx:2', name: 'web', start: true, networks: [{ name: 'shop_net', aliases: [] }] })
    expect(body.command).toEqual(['nginx', '-g', 'daemon off;'])
    expect(body.mounts).toHaveLength(2)
  })

  it('shows a failed recreate inline and keeps the dialog open', async () => {
    apiFetch.mockRejectedValue(new ApiError(409, 'x', 'CONTAINER_RECREATE_FAILED'))
    const onClose = vi.fn()
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="edit" source={sample} onClose={onClose} />)
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    expect(await screen.findByText(/original container was restored/)).toBeInTheDocument()
    expect(onClose).not.toHaveBeenCalled()
  })
})

describe('CreateContainerDialog recreate failures', () => {
  it.each([
    ['CONTAINER_AUTO_REMOVE', /removed automatically when it stops.*Nothing was changed/],
    ['CONTAINER_RECREATE_RESTORE_FAILED', /restoring the original container failed/],
  ])('explains %s without claiming the original was restored', async (code, text) => {
    apiFetch.mockRejectedValue(new ApiError(409, 'x', code))
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="edit" source={sample} onClose={() => {}} />)
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    expect(await screen.findByText(text)).toBeInTheDocument()
    expect(screen.queryByText(/original container was restored/)).toBeNull()
  })
})

describe('CreateContainerDialog unchanged edit', () => {
  it('posts exactly the original cmd, even with quotes, backslashes and empty arguments', async () => {
    apiFetch.mockResolvedValue({ id: 'c2', name: 'web' })
    const cmd = ['sh', '-c', 'echo "hi" && echo \'x\' \\', '']
    wrap(<CreateContainerDialog hostId="h1" isAdmin mode="edit" source={{ ...sample, cmd }} onClose={() => {}} />)
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    await waitFor(() => expect(call('POST')).toBeDefined())
    expect((call('POST')![1] as { body: { command: string[] } }).body.command).toEqual(cmd)
  })
})

describe('CreateContainerDialog edit mode keeps privileged and host network', () => {
  it('shows the prefilled flags to admins and sends them', async () => {
    apiFetch.mockResolvedValue({ id: 'c2', name: 'web' })
    wrap(<CreateContainerDialog hostId="h1" isAdmin mode="edit" source={{ ...sample, privileged: true, hostNetwork: true, ports: [], networks: [] }} onClose={() => {}} />)
    expect(screen.getByLabelText(/Privileged/)).toBeChecked()
    expect(screen.getByLabelText(/host network/)).toBeChecked()
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    await waitFor(() => expect(call('POST')).toBeDefined())
    expect((call('POST')![1] as { body: unknown }).body).toMatchObject({ privileged: true, hostNetwork: true })
  })

  it('shows every network of the container, lets you edit them and posts them all', async () => {
    apiFetch.mockResolvedValue({ id: 'c2', name: 'web' })
    const two = [sample.networks[0], { ...sample.networks[0], name: 'other_net', aliases: ['www'] }]
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="edit" source={{ ...sample, networks: two }} onClose={() => {}} />)
    expect(screen.queryByText(/Only one is kept/)).toBeNull()
    expect(screen.getByLabelText('Network 1 name')).toHaveValue('shop_net')
    expect(screen.getByLabelText('Network 2 name')).toHaveValue('other_net')
    expect(screen.getByLabelText('Network 2 aliases')).toHaveValue('www')
    fireEvent.change(screen.getByLabelText('Network 2 aliases'), { target: { value: 'www, shop' } })
    fireEvent.click(screen.getByRole('button', { name: 'Add network' }))
    fireEvent.change(screen.getByLabelText('Network 3 name'), { target: { value: 'third' } })
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    await waitFor(() => expect(call('POST')).toBeDefined())
    expect((call('POST')![1] as { body: { networks: unknown } }).body.networks).toEqual([
      { name: 'shop_net', aliases: [] },
      { name: 'other_net', aliases: ['www', 'shop'] },
      { name: 'third', aliases: [] },
    ])
  })

  it('lists anonymous volumes as anonymous instead of as hash-named mounts', () => {
    const hash = 'b'.repeat(64)
    const mounts = [...sample.mounts, { type: 'volume', name: hash, source: '/x', destination: '/var/lib/anon', readOnly: false }]
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="edit" source={{ ...sample, mounts }} onClose={() => {}} />)
    expect(screen.getByText(/Anonymous volumes/)).toHaveTextContent('/var/lib/anon')
    expect(screen.queryByDisplayValue(hash)).toBeNull()
  })
})

describe('CreateContainerDialog in duplicate mode', () => {
  it('starts with an empty name and no host ports and posts to duplicate', async () => {
    apiFetch.mockResolvedValue({ id: 'c3', name: 'web-2' })
    const onDone = vi.fn()
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="duplicate" source={sample} onClose={() => {}} onDone={onDone} />)
    expect(screen.getByLabelText('Name')).toHaveValue('')
    expect(screen.getByLabelText('Port 1 host port')).toHaveValue('')
    fireEvent.change(screen.getByLabelText('Name'), { target: { value: 'web-2' } })
    fireEvent.click(screen.getByRole('button', { name: 'Duplicate' }))
    await waitFor(() => expect(onDone).toHaveBeenCalledWith('c3'))
    expect(call('POST')![0]).toBe('/hosts/h1/containers/c1/duplicate')
    expect((call('POST')![1] as { body: { name: string } }).body.name).toBe('web-2')
  })

  it('requires a name', () => {
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="duplicate" source={sample} onClose={() => {}} />)
    fireEvent.click(screen.getByRole('button', { name: 'Duplicate' }))
    expect(screen.getByText('Enter a name for the copy.')).toBeInTheDocument()
    expect(call('POST')).toBeUndefined()
  })
})

describe('CreateContainerDialog host address', () => {
  const loopback = { ...sample, ports: [{ containerPort: 5432, protocol: 'tcp', hostIp: '127.0.0.1', hostPort: 5432 }] }

  it('shows the address of an existing port and posts it unchanged', async () => {
    apiFetch.mockResolvedValue({ id: 'c2', name: 'web' })
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="edit" source={loopback} onClose={() => {}} />)
    expect(screen.getByLabelText('Port 1 host address')).toHaveValue('127.0.0.1')
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    fireEvent.click(screen.getByRole('button', { name: 'Recreate container' }))
    await waitFor(() => expect(call('POST')).toBeDefined())
    expect((call('POST')![1] as { body: { ports: unknown } }).body.ports).toEqual([
      { hostPort: 5432, containerPort: 5432, protocol: 'tcp', hostIp: '127.0.0.1' },
    ])
  })

  it('refuses a host name as address without a request', () => {
    wrap(<CreateContainerDialog hostId="h1" isAdmin={false} mode="edit" source={loopback} onClose={() => {}} />)
    fireEvent.change(screen.getByLabelText('Port 1 host address'), { target: { value: 'localhost' } })
    fireEvent.click(screen.getByRole('button', { name: 'Review changes' }))
    expect(screen.getByRole('alert')).toHaveTextContent('IP address')
    expect(screen.queryByRole('button', { name: 'Recreate container' })).toBeNull()
  })
})

describe('ContainerResourcesDialog', () => {
  it('sends memory in bytes, cpus and a changed restart policy, 0 passed on where no limit is set', async () => {
    apiFetch.mockResolvedValue(undefined)
    const onClose = vi.fn()
    wrap(<ContainerResourcesDialog hostId="h1" container={sample} onClose={onClose} />)
    fireEvent.change(screen.getByLabelText('Memory limit (MiB)'), { target: { value: '512' } })
    fireEvent.change(screen.getByLabelText('CPUs'), { target: { value: '0' } })
    fireEvent.change(screen.getByLabelText('Restart policy'), { target: { value: 'always' } })
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(call('PATCH')![0]).toBe('/hosts/h1/containers/c1/resources')
    expect((call('PATCH')![1] as { body: unknown }).body).toEqual({ memoryBytes: 512 * 1024 * 1024, cpus: 0, restartPolicy: 'always' })
  })

  it('prefills the current memory and CPU limits and sends them as unchanged', async () => {
    apiFetch.mockResolvedValue(undefined)
    const onClose = vi.fn()
    wrap(<ContainerResourcesDialog hostId="h1" container={{ ...sample, memoryBytes: 512 * 1024 * 1024, cpus: 1.5 }} onClose={onClose} />)
    expect(screen.getByLabelText('Memory limit (MiB)')).toHaveValue('512')
    expect(screen.getByLabelText('CPUs')).toHaveValue('1.5')
    fireEvent.change(screen.getByLabelText('Restart policy'), { target: { value: 'always' } })
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect((call('PATCH')![1] as { body: unknown }).body).toEqual({ memoryBytes: null, cpus: null, restartPolicy: 'always' })
  })

  it('keeps the limits it opened with when the container refetches with new limits', async () => {
    apiFetch.mockResolvedValue(undefined)
    const onClose = vi.fn()
    const client = new QueryClient()
    const before = { ...sample, memoryBytes: 512 * 1024 * 1024, cpus: 1.5 }
    const { rerender } = render(
      <QueryClientProvider client={client}>
        <ContainerResourcesDialog hostId="h1" container={before} onClose={onClose} />
      </QueryClientProvider>,
    )
    rerender(
      <QueryClientProvider client={client}>
        <ContainerResourcesDialog hostId="h1" container={{ ...before, memoryBytes: 1024 * 1024 * 1024, cpus: 2 }} onClose={onClose} />
      </QueryClientProvider>,
    )
    fireEvent.change(screen.getByLabelText('Restart policy'), { target: { value: 'always' } })
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect((call('PATCH')![1] as { body: unknown }).body).toEqual({ memoryBytes: null, cpus: null, restartPolicy: 'always' })
  })

  it('rejects an empty change when the prefilled limits are untouched', () => {
    wrap(<ContainerResourcesDialog hostId="h1" container={{ ...sample, memoryBytes: 512 * 1024 * 1024, cpus: 1.5 }} onClose={() => {}} />)
    // the form starts with the current limits; without them an untouched form would be empty for a different reason
    expect(screen.getByLabelText('Memory limit (MiB)')).toHaveValue('512')
    expect(screen.getByLabelText('CPUs')).toHaveValue('1.5')
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    expect(screen.getByText('Change at least one value.')).toBeInTheDocument()
    expect(screen.getByLabelText('Memory limit (MiB)')).toHaveValue('512')
    expect(call('PATCH')).toBeUndefined()
  })

  it('refuses 0 for a set limit without a request and points to Duplicate', () => {
    wrap(<ContainerResourcesDialog hostId="h1" container={{ ...sample, memoryBytes: 512 * 1024 * 1024, cpus: 1.5 }} onClose={() => {}} />)
    fireEvent.change(screen.getByLabelText('Memory limit (MiB)'), { target: { value: '0' } })
    fireEvent.change(screen.getByLabelText('CPUs'), { target: { value: '0' } })
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    expect(screen.getAllByText(/cannot be removed.*Duplicate/)).toHaveLength(2)
    expect(call('PATCH')).toBeUndefined()
  })

  it('does not promise that 0 removes a limit', () => {
    wrap(<ContainerResourcesDialog hostId="h1" container={sample} onClose={() => {}} />)
    expect(screen.getByText(/Docker cannot remove a limit/)).toBeInTheDocument()
    expect(screen.queryByText(/enter 0 to remove/)).toBeNull()
  })

  it('explains a server refusal to remove a limit', async () => {
    apiFetch.mockRejectedValue(new ApiError(409, 'x', 'RESOURCE_LIMIT_NOT_REMOVABLE'))
    const onClose = vi.fn()
    wrap(<ContainerResourcesDialog hostId="h1" container={sample} onClose={onClose} />)
    fireEvent.change(screen.getByLabelText('CPUs'), { target: { value: '0' } })
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/nothing was changed/)
    expect(onClose).not.toHaveBeenCalled()
  })

  it('rejects memory below 6 MiB and an empty change without a request', () => {
    wrap(<ContainerResourcesDialog hostId="h1" container={sample} onClose={() => {}} />)
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    expect(screen.getByText('Change at least one value.')).toBeInTheDocument()
    fireEvent.change(screen.getByLabelText('Memory limit (MiB)'), { target: { value: '3' } })
    fireEvent.click(screen.getByRole('button', { name: 'Apply limits' }))
    expect(screen.getByText('Use at least 6 MiB.')).toBeInTheDocument()
    expect(call('PATCH')).toBeUndefined()
  })
})

function renderDetails(details: typeof sample) {
  apiFetch.mockImplementation((path: string) => {
    if (path === '/auth/me') return Promise.resolve({ username: 'u', role, setupRequired: false })
    if (path.includes('/stats/history')) return Promise.resolve({ range: '24h', from: '', to: '', bucketSeconds: 60, seriesTotal: 0, truncated: false, series: [] })
    return Promise.resolve(details)
  })
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={['/environments/h1/containers/c1']}>
        <Routes>
          <Route path="/environments/:id/containers/:cid" element={<ContainerDetailsPage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

describe('ContainerDetailsPage edit actions', () => {
  it('offers Edit, Duplicate and Limits to operators', async () => {
    role = 'OPERATOR'
    renderDetails(sample)
    expect(await screen.findByRole('button', { name: 'Edit' })).toBeEnabled()
    expect(screen.getByRole('button', { name: 'Duplicate' })).toBeEnabled()
    fireEvent.click(screen.getByRole('button', { name: 'Resource limits' }))
    expect(await screen.findByRole('button', { name: 'Apply limits' })).toBeInTheDocument()
  })

  it('disables the actions for operators when the container is privileged or uses the host network', async () => {
    role = 'OPERATOR'
    renderDetails({ ...sample, privileged: true })
    expect(await screen.findByRole('button', { name: 'Edit' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Duplicate' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Resource limits' })).toBeEnabled()
    expect(screen.getByText(/needs an administrator/)).toBeInTheDocument()
  })

  it('hides the actions from viewers', async () => {
    role = 'VIEWER'
    renderDetails(sample)
    await screen.findByRole('heading', { name: 'web', level: 1 })
    expect(screen.queryByRole('button', { name: 'Edit' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Duplicate' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Resource limits' })).toBeNull()
  })

  it('disables them with a reason for compose-managed containers', async () => {
    role = 'ADMIN'
    renderDetails({ ...sample, composeProject: 'shop', composeService: 'web' })
    expect(await screen.findByRole('button', { name: 'Edit' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Duplicate' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Resource limits' })).toBeDisabled()
    expect(screen.getByText(/managed by the deployment shop/)).toBeInTheDocument()
  })
})
