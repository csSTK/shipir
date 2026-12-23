import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../../shared/api/client.ts'
import { ComposeWizard } from './ComposeWizard.tsx'

const apiFetch = vi.fn()
vi.mock('../../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

// Some tests replace navigator.clipboard; put back whatever was there (or nothing) so no test sees another's override.
const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard')

afterEach(() => {
  cleanup()
  apiFetch.mockReset()
  if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard)
  else delete (navigator as { clipboard?: unknown }).clipboard
})

function serve(proxy: unknown, managed: unknown = { instance: null, setupBlockedReason: null }) {
  apiFetch.mockImplementation((path: string) => {
    if (path === '/hosts/h1/proxy/managed') return Promise.resolve(managed)
    if (path === '/hosts/h1/proxy') return proxy instanceof Error ? Promise.reject(proxy) : Promise.resolve(proxy)
    if (path === '/compose/proxy-templates/traefik') return Promise.resolve({ yaml: 'services:\n  traefik: {}\n' })
    if (path === '/compose/generate') return Promise.resolve({ yaml: 'services: {}\n' })
    return Promise.reject(new ApiError(404, 'x', 'NOT_FOUND'))
  })
}

function open() {
  render(
    <MemoryRouter>
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <ComposeWizard hostId="h1" onContinue={() => {}} />
      </QueryClientProvider>
    </MemoryRouter>,
  )
}
const group = () => screen.getByRole('group', { name: 'Service 1 domain' })

describe('wizard domain section', () => {
  it('shows the detected proxy and prefills proxy and network once a host is typed', async () => {
    serve({ visible: true, proxy: 'CADDY', container: 'caddy', network: 'edge' })
    open()
    expect(await within(group()).findByText(/Caddy detected \(caddy\) on network edge/)).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Add port to service 1' }))
    fireEvent.change(screen.getByLabelText('Service 1 port 1 container'), { target: { value: '3000' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    expect(screen.getByLabelText('Service 1 domain proxy')).toHaveValue('CADDY')
    expect(screen.getByLabelText('Service 1 domain network')).toHaveValue('edge')
    expect(screen.getByLabelText('Service 1 domain port')).toHaveValue('3000')
  })

  it('sends the domain in the generate request', async () => {
    serve({ visible: true, proxy: 'TRAEFIK', container: 'traefik', network: 'proxy' })
    open()
    await within(group()).findByText(/Traefik detected/)
    fireEvent.change(screen.getByLabelText('Service 1 name'), { target: { value: 'web' } })
    fireEvent.change(screen.getByLabelText('Service 1 image'), { target: { value: 'nginx' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain port'), { target: { value: '80' } })
    fireEvent.click(screen.getByRole('button', { name: 'Preview YAML' }))
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/compose/generate', expect.anything()))
    const body = apiFetch.mock.calls.find((c) => c[0] === '/compose/generate')![1].body
    expect(body.spec.services[0].domain).toEqual({ host: 'app.example.com', port: 80, proxy: 'TRAEFIK', network: 'proxy' })
  })

  it('exposes Traefik entrypoint and cert resolver, sends them and hides them for Caddy', async () => {
    serve({ visible: true, proxy: 'TRAEFIK', container: 'traefik', network: 'proxy' })
    open()
    await within(group()).findByText(/Traefik detected/)
    fireEvent.change(screen.getByLabelText('Service 1 name'), { target: { value: 'web' } })
    fireEvent.change(screen.getByLabelText('Service 1 image'), { target: { value: 'nginx' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain port'), { target: { value: '80' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain entrypoint'), { target: { value: 'https' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain cert resolver'), { target: { value: 'le' } })
    fireEvent.click(screen.getByRole('button', { name: 'Preview YAML' }))
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/compose/generate', expect.anything()))
    const body = apiFetch.mock.calls.find((c) => c[0] === '/compose/generate')![1].body
    expect(body.spec.services[0].domain).toEqual({ host: 'app.example.com', port: 80, proxy: 'TRAEFIK', network: 'proxy', entrypoint: 'https', certResolver: 'le' })
    fireEvent.change(screen.getByLabelText('Service 1 domain proxy'), { target: { value: 'CADDY' } })
    expect(screen.queryByLabelText('Service 1 domain entrypoint')).not.toBeInTheDocument()
  })

  it('shows a field error for an invalid domain and does not call generate', async () => {
    serve({ visible: true, proxy: null, container: null, network: null })
    open()
    fireEvent.change(screen.getByLabelText('Service 1 name'), { target: { value: 'web' } })
    fireEvent.change(screen.getByLabelText('Service 1 image'), { target: { value: 'nginx' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'Bad_Host' } })
    fireEvent.click(screen.getByRole('button', { name: 'Preview YAML' }))
    expect(await screen.findByText(/lowercase domain name/)).toBeInTheDocument()
    expect(apiFetch).not.toHaveBeenCalledWith('/compose/generate', expect.anything())
  })

  it('offers the Traefik template when no proxy is detected and copies it', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    serve({ visible: true, proxy: null, container: null, network: null })
    open()
    expect(await within(group()).findByText(/No reverse proxy detected/)).toBeInTheDocument()
    fireEvent.click(within(group()).getByRole('button', { name: 'Copy Traefik template' }))
    await waitFor(() => expect(writeText).toHaveBeenCalledWith('services:\n  traefik: {}\n'))
    const copied = await within(group()).findByText('Copied')
    expect(copied.closest('[role="status"]')).not.toBeNull()
  })

  it('explains that the Traefik template needs ACME_EMAIL and that only an ADMIN may deploy it', async () => {
    serve({ visible: true, proxy: null, container: null, network: null })
    open()
    const hint = await within(group()).findByText(/ACME_EMAIL/)
    expect(hint).toHaveTextContent(/ADMIN/)
  })

  it('says detection is unavailable instead of "no proxy" when the host is not fully visible', async () => {
    serve({ visible: false, proxy: null, container: null, network: null })
    open()
    expect(await within(group()).findByText(/Proxy detection is not available/)).toBeInTheDocument()
    expect(within(group()).queryByText(/No reverse proxy detected/)).not.toBeInTheDocument()
    expect(within(group()).queryByRole('button', { name: 'Copy Traefik template' })).not.toBeInTheDocument()
  })

  it('still works when detection fails', async () => {
    serve(new ApiError(500, 'boom', 'X'))
    open()
    expect(screen.getByLabelText('Service 1 domain host')).toBeInTheDocument()
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/proxy'))
    expect(within(group()).queryByText(/detected/)).not.toBeInTheDocument()
  })

  it('reports a failed copy when the clipboard is unavailable', async () => {
    Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true })
    serve({ visible: true, proxy: null, container: null, network: null })
    open()
    fireEvent.click(await within(group()).findByRole('button', { name: 'Copy Traefik template' }))
    expect(await within(group()).findByText('Could not copy the template.')).toBeInTheDocument()
    expect(within(group()).getByText('Could not copy the template.').closest('[role="status"]')).not.toBeNull()
  })

  it('keeps a proxy the user picked before typing the host', async () => {
    serve({ visible: true, proxy: 'CADDY', container: 'caddy', network: 'edge' })
    open()
    await within(group()).findByText(/Caddy detected/)
    fireEvent.change(screen.getByLabelText('Service 1 domain proxy'), { target: { value: 'TRAEFIK' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    expect(screen.getByLabelText('Service 1 domain proxy')).toHaveValue('TRAEFIK')
    expect(screen.getByLabelText('Service 1 domain network')).toHaveValue('edge')
  })

  it('does not restore a network the user cleared when the host is retyped', async () => {
    serve({ visible: true, proxy: 'CADDY', container: 'caddy', network: 'edge' })
    open()
    await within(group()).findByText(/Caddy detected/)
    const host = screen.getByLabelText('Service 1 domain host')
    fireEvent.change(host, { target: { value: 'app.example.com' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain network'), { target: { value: '' } })
    fireEvent.change(host, { target: { value: '' } })
    fireEvent.change(host, { target: { value: 'other.example.com' } })
    expect(screen.getByLabelText('Service 1 domain network')).toHaveValue('')
  })

  it('does not request proxy detection while the wizard is inactive', () => {
    serve({ visible: true, proxy: null, container: null, network: null })
    render(
      <QueryClientProvider client={new QueryClient()}>
        <ComposeWizard hostId="h1" active={false} onContinue={() => {}} />
      </QueryClientProvider>,
    )
    expect(apiFetch).not.toHaveBeenCalledWith('/hosts/h1/proxy')
  })

  it('gives every field an accessible name that contains its visible label, with no repeated visible labels', async () => {
    serve({ visible: true, proxy: 'TRAEFIK', container: 'traefik', network: 'proxy' })
    open()
    await within(group()).findByText(/Traefik detected/)
    fireEvent.click(screen.getByRole('button', { name: 'Add service' }))
    for (const name of ['Add port to service 1', 'Add env var to service 1', 'Add volume to service 1', 'Add port to service 2', 'Add env var to service 2', 'Add volume to service 2', 'Add network', 'Add volume']) {
      const buttons = screen.getAllByRole('button', { name })
      fireEvent.click(buttons[buttons.length - 1])
    }
    const visible: string[] = []
    const controls = document.querySelectorAll('input:not([type="checkbox"]), select')
    expect(controls.length).toBeGreaterThan(30)
    for (const control of controls) {
      const label = document.querySelector(`label[for="${control.id}"]`)!
      const bare = label.classList.contains('visually-hidden')
      const accessibleName = control.getAttribute('aria-label') ?? label.textContent!
      if (!bare) {
        visible.push(label.textContent!)
        expect(accessibleName.toLowerCase(), `field "${label.textContent}"`).toContain(label.textContent!.toLowerCase())
      }
    }
    expect(visible.filter((v, i) => visible.indexOf(v) !== i), 'repeated visible labels').toEqual([])
  })
  it('labels the columns of the ports, environment and volume rows with visible headers', () => {
    serve({ visible: false })
    open()
    fireEvent.click(screen.getByText('Advanced options'))
    for (const name of ['Add port to service 1', 'Add env var to service 1', 'Add volume to service 1']) fireEvent.click(screen.getByRole('button', { name }))
    const columns = (legend: string) => within(screen.getByText(legend, { selector: 'legend' }).closest('fieldset')!)
    for (const h of ['Host', 'Container port', 'Protocol']) expect(columns('Ports').getByText(h)).toBeVisible()
    for (const h of ['Variable name', 'Value']) expect(columns('Environment').getByText(h)).toBeVisible()
    for (const h of ['Volume or path', 'Path in container']) expect(columns('Volumes').getByText(h)).toBeVisible()
    // Headers are visual only: the inputs keep their own accessible names.
    expect(screen.getByLabelText('Service 1 port 1 host')).toBeInTheDocument()
  })

  it('says that mounting a server folder needs an administrator', () => {
    serve({ visible: false })
    open()
    fireEvent.click(screen.getByText('Advanced options'))
    fireEvent.click(screen.getByRole('button', { name: 'Add volume to service 1' }))
    expect(screen.getByText(/only administrators/i)).toBeVisible()
    expect(screen.getByLabelText('Service 1 mount 1 source')).not.toHaveAttribute('placeholder', expect.stringContaining('./'))
  })

  it('starts with the advanced sections closed and opens them for seeded content or invalid fields', () => {
    serve({ visible: false })
    open()
    expect(screen.getByText('Advanced options').closest('details')).not.toHaveAttribute('open')
    fireEvent.click(screen.getByText('Advanced options'))
    expect(screen.getByText('Advanced options').closest('details')).toHaveAttribute('open')
  })

  it('shows no column headers while a list is empty', () => {
    serve({ visible: false })
    open()
    expect(screen.queryByText('Variable name')).not.toBeInTheDocument()
  })

  it('does not offer Caddy labels on a host with a managed Caddy and points to Domains', async () => {
    serve({ visible: true, proxy: null, container: null, network: null }, { instance: { type: 'CADDY' }, setupBlockedReason: null })
    open()
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    expect(await within(group()).findByText(/does not read Docker labels/)).toBeInTheDocument()
    expect(within(group()).getByRole('link', { name: 'Open Domains' })).toHaveAttribute('href', '/environments/h1/domains')
    expect(within(screen.getByLabelText('Service 1 domain proxy')).queryByRole('option', { name: 'Caddy' })).toBeNull()
    expect(within(screen.getByLabelText('Service 1 domain proxy')).getByRole('option', { name: 'Traefik' })).toBeInTheDocument()
    expect(within(group()).queryByText(/No reverse proxy detected/)).toBeNull()
  })

  it('switches an already chosen Caddy back to Traefik once the managed Caddy is known', async () => {
    serve({ visible: true, proxy: null, container: null, network: null }, { instance: { type: 'CADDY' }, setupBlockedReason: null })
    open()
    fireEvent.change(screen.getByLabelText('Service 1 domain proxy'), { target: { value: 'CADDY' } })
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    await waitFor(() => expect(screen.getByLabelText('Service 1 domain proxy')).toHaveValue('TRAEFIK'))
  })

  it('keeps offering Caddy on a host with a managed Traefik or no managed proxy', async () => {
    serve({ visible: true, proxy: null, container: null, network: null }, { instance: { type: 'TRAEFIK' }, setupBlockedReason: null })
    open()
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/hosts/h1/proxy/managed'))
    expect(within(screen.getByLabelText('Service 1 domain proxy')).getByRole('option', { name: 'Caddy' })).toBeInTheDocument()
    expect(within(group()).queryByText(/does not read Docker labels/)).toBeNull()
  })

  it('points to Domains on a host with a managed Traefik and offers no dead end', async () => {
    serve({ visible: true, proxy: null, container: null, network: null }, { instance: { type: 'TRAEFIK' }, setupBlockedReason: null })
    open()
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    expect(await within(group()).findByText(/managed Traefik proxy/)).toBeInTheDocument()
    expect(within(group()).getByRole('link', { name: 'Open Domains' })).toHaveAttribute('href', '/environments/h1/domains')
    expect(within(group()).queryByText(/No reverse proxy detected/)).toBeNull()
    expect(screen.getByLabelText('Service 1 domain network')).toHaveValue('')
  })

  it('still shows the own proxy that was detected next to the managed Traefik hint', async () => {
    serve({ visible: true, proxy: 'TRAEFIK', container: 'mine', network: 'edge' }, { instance: { type: 'TRAEFIK' }, setupBlockedReason: null })
    open()
    expect(await within(group()).findByText(/Traefik detected \(mine\) on network edge/)).toBeInTheDocument()
    fireEvent.change(screen.getByLabelText('Service 1 domain host'), { target: { value: 'app.example.com' } })
    expect(await within(group()).findByText(/managed Traefik proxy/)).toBeInTheDocument()
    expect(within(group()).getByText(/Traefik detected \(mine\) on network edge/)).toBeInTheDocument()
    expect(screen.getByLabelText('Service 1 domain network')).toHaveValue('edge')
  })

  it('sends the host id with the generate request and skips the managed lookup without a domain', async () => {
    serve({ visible: true, proxy: null, container: null, network: null })
    open()
    fireEvent.change(screen.getByLabelText('Service 1 name'), { target: { value: 'web' } })
    fireEvent.change(screen.getByLabelText('Service 1 image'), { target: { value: 'nginx' } })
    fireEvent.click(screen.getByRole('button', { name: 'Preview YAML' }))
    await waitFor(() => expect(apiFetch).toHaveBeenCalledWith('/compose/generate', expect.anything()))
    expect(apiFetch.mock.calls.find((c) => c[0] === '/compose/generate')![1].body.hostId).toBe('h1')
    expect(apiFetch).not.toHaveBeenCalledWith('/hosts/h1/proxy/managed')
  })
})
