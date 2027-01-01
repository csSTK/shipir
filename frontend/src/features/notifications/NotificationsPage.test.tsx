import { QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { queryClient } from '../../app/queryClient.ts'
import { apiFetch } from '../../shared/api/client.ts'
import { i18n } from '../../shared/i18n/index.ts'
import { NotificationsPage } from './NotificationsPage.tsx'
import { NOTIFICATION_TYPES, NOTIFICATION_TYPE_LABELS, useUnreadCount, type NotificationType } from './api.ts'

vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

type N = {
  id: string
  type: NotificationType
  hostId: string | null
  hostName: string
  deploymentId: string | null
  deploymentName: string | null
  containerId: string | null
  containerName: string | null
  message: string
  errorCode?: string | null
  read: boolean
  createdAt: string
}
const base = { deploymentId: null, deploymentName: null, containerId: null, containerName: null }
const down: N = {
  ...base, id: 'n1', type: 'HOST_DOWN', hostId: 'h1', hostName: 'Staging',
  message: 'Staging is unreachable', read: false, createdAt: new Date().toISOString(),
}
const up: N = {
  ...base, id: 'n2', type: 'HOST_UP', hostId: null, hostName: 'Old box',
  message: 'Old box is back', read: true, createdAt: new Date(Date.now() - 3_600_000).toISOString(),
}
const deployFailed: N = {
  ...base, id: 'n3', type: 'DEPLOYMENT_FAILED', hostId: 'h1', hostName: 'Staging',
  deploymentId: 'd1', deploymentName: 'web', message: 'web failed to deploy', read: false,
  createdAt: new Date().toISOString(),
}
const crashed: N = {
  ...base, id: 'n4', type: 'CONTAINER_CRASHED', hostId: 'h1', hostName: 'Staging',
  containerId: 'c1', containerName: 'nginx', message: 'nginx crashed', read: false,
  createdAt: new Date().toISOString(),
}
const deletedDeployment: N = {
  ...base, id: 'n5', type: 'DEPLOYMENT_FAILED', hostId: 'h1', hostName: 'Staging',
  deploymentName: 'old-api', message: 'old-api failed to deploy', read: true,
  createdAt: new Date().toISOString(),
}
const gitFailed: N = {
  ...base, id: 'n6', type: 'GIT_AUTO_UPDATE_FAILED', hostId: 'h1', hostName: 'Staging',
  deploymentId: 'd1', deploymentName: 'web', message: 'web auto-update failed', read: true,
  createdAt: new Date().toISOString(),
}

const imageApplied: N = {
  ...base, id: 'n7', type: 'IMAGE_UPDATE_APPLIED', hostId: 'h1', hostName: 'Staging',
  deploymentId: 'd1', deploymentName: 'web', message: 'web images updated', read: false,
  createdAt: new Date().toISOString(),
}
const imageFailed: N = {
  ...base, id: 'n8', type: 'IMAGE_UPDATE_FAILED', hostId: 'h1', hostName: 'Staging',
  deploymentId: 'd1', deploymentName: 'web', message: 'web image update failed', read: false,
  createdAt: new Date().toISOString(),
}
const uptimeDown: N = {
  ...base, id: 'n9', type: 'UPTIME_DOWN', hostId: 'h1', hostName: 'Staging',
  deploymentId: 'd1', deploymentName: 'web', message: 'Uptime check "home" is down', read: false,
  createdAt: new Date().toISOString(),
}
const uptimeUp: N = {
  ...base, id: 'n10', type: 'UPTIME_UP', hostId: 'h1', hostName: 'Staging',
  deploymentId: 'd1', deploymentName: 'web', message: 'Uptime check "home" is back up', read: false,
  createdAt: new Date().toISOString(),
}

const vulnerabilities: N = {
  ...base, id: 'n11', type: 'VULNERABILITIES_FOUND', hostId: 'h1', hostName: 'Staging',
  message: 'New vulnerabilities found', read: false, createdAt: new Date().toISOString(),
}

let items: N[]
let calls: string[]

beforeEach(() => {
  queryClient.clear()
  items = [down, up]
  calls = []
  apiFetchMock.mockImplementation(async (path, options) => {
    const method = options?.method ?? 'GET'
    calls.push(`${method} ${path}`)
    if (method === 'POST' && path === '/notifications/read-all') {
      items = items.map((n) => ({ ...n, read: true }))
      return undefined as never
    }
    if (method === 'POST' && path.endsWith('/read')) {
      const id = path.split('/')[2]
      items = items.map((n) => (n.id === id ? { ...n, read: true } : n))
      return undefined as never
    }
    if (path === '/notifications/unread-count') {
      return { count: items.filter((n) => !n.read).length } as never
    }
    if (path.startsWith('/notifications')) {
      const unreadOnly = path.includes('unreadOnly=true')
      const all = unreadOnly ? items.filter((n) => !n.read) : items
      const params = new URL(path, 'http://x').searchParams
      const page = Number(params.get('page') ?? 0)
      const size = Number(params.get('size') ?? all.length)
      return { content: all.slice(page * size, (page + 1) * size), totalElements: all.length } as never
    }
    throw new Error(`unexpected ${method} ${path}`)
  })
})
afterEach(() => {
  cleanup()
  vi.resetAllMocks()
})

function Badge() {
  const { data } = useUnreadCount()
  return <p data-testid="badge">{data?.count ?? '-'}</p>
}

function renderPage() {
  render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter>
        <Badge />
        <NotificationsPage />
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

describe('NotificationsPage', () => {
  it.each([
    ['UNHEALTHY_ROLLED_BACK', 'The updated containers did not become healthy. The previous images were restored.'],
    ['UP_FAILED_NOT_ROLLED_BACK', 'The updated containers could not be started. The previous images could not be restored.'],
    ['PULL_FAILED', 'The new images could not be pulled. Nothing was changed.'],
    ['TIMEOUT_NOT_ROLLED_BACK', 'The update took too long. The previous images could not be restored.'],
    ['ERROR_ROLLED_BACK', 'An unexpected error occurred. The previous images were restored.'],
    ['SOMETHING_NEW', 'The update could not be completed.'],
    ['UNHEALTHY', 'The updated containers did not become healthy.'],
  ])('shows reason and rollback outcome for IMAGE_UPDATE_FAILED %s', async (errorCode, text) => {
    items = [{ ...imageFailed, errorCode }]
    renderPage()
    expect(await screen.findByText(text)).toBeInTheDocument()
    expect(screen.queryByText(errorCode)).not.toBeInTheDocument()
  })

  it('shows the German reason and rollback outcome', async () => {
    await i18n.changeLanguage('de')
    try {
      items = [{ ...imageFailed, errorCode: 'UNHEALTHY_ROLLED_BACK' }]
      renderPage()
      expect(
        await screen.findByText(
          'Die aktualisierten Container wurden nicht gesund. Die vorherigen Images wurden wiederhergestellt.',
        ),
      ).toBeInTheDocument()
    } finally {
      await i18n.changeLanguage('en')
    }
  })

  it('shows no detail line without an error code', async () => {
    items = [imageFailed]
    renderPage()
    await screen.findByText('Image update of "web" failed.')
    expect(document.querySelector('.notif__detail')).toBeNull()
  })

  it('renders the image update types with labels instead of crashing', async () => {
    items = [imageApplied, imageFailed]
    renderPage()
    expect(await screen.findByText('Image update applied to "web".')).toBeInTheDocument()
    expect(screen.getByText('Image update of "web" failed.')).toBeInTheDocument()
    expect(screen.getByText('Image update applied')).toBeInTheDocument()
    expect(screen.getByText('Image update failed')).toBeInTheDocument()
  })

  it('renders the uptime types with labels instead of crashing', async () => {
    items = [uptimeDown, uptimeUp]
    renderPage()
    expect(await screen.findByText('Uptime check of "web" is down.')).toBeInTheDocument()
    expect(screen.getByText('Uptime check of "web" is back up.')).toBeInTheDocument()
    expect(screen.getByText('Uptime check down')).toBeInTheDocument()
    expect(screen.getByText('Uptime check up')).toBeInTheDocument()
  })

  it('renders VULNERABILITIES_FOUND with its label and a message linking to the host', async () => {
    items = [vulnerabilities]
    renderPage()
    expect(await screen.findByText('New vulnerabilities were found in the running containers of "Staging".')).toBeInTheDocument()
    expect(screen.getByText('Vulnerabilities found')).toBeInTheDocument()
  })

  it('links a VULNERABILITIES_FOUND row to the report, narrowed to its deployment', async () => {
    items = [{ ...vulnerabilities, deploymentId: 'd9', deploymentName: 'shop' }, { ...vulnerabilities, id: 'n12' }]
    renderPage()
    await screen.findAllByText('Vulnerabilities found')
    const hrefs = screen.getAllByRole('link', { name: 'View vulnerabilities' }).map((l) => l.getAttribute('href'))
    expect(hrefs).toEqual(['/environments/h1/vulnerabilities?deployment=d9', '/environments/h1/vulnerabilities'])
  })

  it('has a label for every notification type', () => {
    for (const type of NOTIFICATION_TYPES) expect(NOTIFICATION_TYPE_LABELS[type]).toBeTruthy()
    expect(NOTIFICATION_TYPES).toContain('IMAGE_UPDATE_APPLIED')
    expect(NOTIFICATION_TYPES).toContain('IMAGE_UPDATE_FAILED')
    expect(NOTIFICATION_TYPES).toContain('UPTIME_DOWN')
    expect(NOTIFICATION_TYPES).toContain('UPTIME_UP')
    expect(NOTIFICATION_TYPES).toContain('VULNERABILITIES_FOUND')
  })

  it('lists notifications, linking only hosts that still exist', async () => {
    renderPage()
    expect(await screen.findByText('Environment "Staging" is down.')).toBeInTheDocument()
    expect(screen.getByText('Environment "Old box" is back up.')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Staging' })).toHaveAttribute('href', '/environments/h1')
    expect(screen.queryByRole('link', { name: 'Old box' })).toBeNull()
    expect(screen.getByText('Host down')).toBeInTheDocument()
    expect(screen.getByText('Host up')).toBeInTheDocument()
  })

  it('labels every notification type', async () => {
    items = [down, up, deployFailed, crashed, gitFailed]
    renderPage()
    expect(await screen.findByText('Deployment failed')).toBeInTheDocument()
    expect(screen.getByText('Container crashed')).toBeInTheDocument()
    expect(screen.getByText('Git auto-update failed')).toBeInTheDocument()
  })

  it('links deployment and container notifications to their target', async () => {
    items = [deployFailed, crashed]
    renderPage()
    expect(await screen.findByRole('link', { name: 'web' })).toHaveAttribute(
      'href',
      '/environments/h1/deployments/d1',
    )
    expect(screen.getByRole('link', { name: 'nginx' })).toHaveAttribute(
      'href',
      '/environments/h1/containers/c1',
    )
  })

  it('shows a deleted deployment by its name without a link', async () => {
    items = [deletedDeployment]
    renderPage()
    expect(await screen.findByText('old-api')).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'old-api' })).toBeNull()
    expect(screen.getByRole('link', { name: 'Staging' })).toHaveAttribute('href', '/environments/h1')
  })

  it('filters to unread', async () => {
    renderPage()
    await screen.findByText('Environment "Old box" is back up.')
    fireEvent.click(screen.getByRole('checkbox', { name: 'Unread only' }))
    await waitFor(() => expect(screen.queryByText('Environment "Old box" is back up.')).toBeNull())
    expect(await screen.findByText('Environment "Staging" is down.')).toBeInTheDocument()
  })

  const many = (count: number, read: boolean): N[] =>
    Array.from({ length: count }, (_, i) => ({ ...down, id: `m${i}`, hostName: `Host ${i}`, read }))

  it('reaches the 51st notification with Load more and hides the button once all are shown', async () => {
    items = many(60, false)
    renderPage()
    expect(await screen.findByText('Environment "Host 0" is down.')).toBeInTheDocument()
    expect(screen.queryByText('Environment "Host 50" is down.')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }))
    expect(await screen.findByText('Environment "Host 50" is down.')).toBeInTheDocument()
    expect(screen.getByText('Environment "Host 59" is down.')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull()
  })

  it('shows an error next to Load more when page 2 fails, and retrying works', async () => {
    items = many(60, false)
    const ok = apiFetchMock.getMockImplementation()!
    let failPage2 = true
    apiFetchMock.mockImplementation(async (path, options) => {
      if (failPage2 && path.includes('page=1')) throw new Error('boom')
      return ok(path, options)
    })
    renderPage()
    await screen.findByText('Environment "Host 0" is down.')
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }))
    expect(await screen.findByRole('alert', {}, { timeout: 5000 })).toHaveTextContent('Could not load more notifications.')
    expect(screen.getByText('Environment "Host 0" is down.')).toBeInTheDocument()
    failPage2 = false
    fireEvent.click(screen.getByRole('button', { name: 'Load more' }))
    expect(await screen.findByText('Environment "Host 59" is down.')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).toBeNull()
  }, 15_000)

  it('keeps keyboard focus on Load more while the next page loads', async () => {
    items = many(60, false)
    const ok = apiFetchMock.getMockImplementation()!
    let release = () => {}
    apiFetchMock.mockImplementation(async (path, options) => {
      if (path.includes('page=1')) await new Promise<void>((resolve) => (release = resolve))
      return ok(path, options)
    })
    renderPage()
    await screen.findByText('Environment "Host 0" is down.')
    const button = screen.getByRole('button', { name: 'Load more' })
    button.focus()
    fireEvent.click(button)
    await waitFor(() => expect(button).toHaveAttribute('aria-busy', 'true'))
    expect(button).toHaveFocus()
    expect(button).not.toBeDisabled()
    release()
    expect(await screen.findByText('Environment "Host 59" is down.')).toBeInTheDocument()
  })

  it('shows no Load more button when everything fits on one page', async () => {
    renderPage()
    await screen.findByText('Environment "Staging" is down.')
    expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull()
  })

  it('pages the unread filter too', async () => {
    items = [...many(55, false), ...many(5, true).map((n, i) => ({ ...n, id: `r${i}` }))]
    renderPage()
    await screen.findByText('Environment "Host 0" is down.')
    fireEvent.click(screen.getByRole('checkbox', { name: 'Unread only' }))
    await waitFor(() => expect(calls.some((c) => c.includes('unreadOnly=true'))).toBe(true))
    fireEvent.click(await screen.findByRole('button', { name: 'Load more' }))
    expect(await screen.findByText('Environment "Host 54" is down.')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull()
  })

  it('marks one as read and lowers the badge', async () => {
    renderPage()
    await waitFor(() => expect(screen.getByTestId('badge')).toHaveTextContent('1'))
    fireEvent.click(await screen.findByRole('button', { name: 'Mark as read' }))
    await waitFor(() => expect(screen.getByTestId('badge')).toHaveTextContent('0'))
    expect(calls).toContain('POST /notifications/n1/read')
    expect(screen.queryByRole('button', { name: 'Mark as read' })).toBeNull()
  })

  it('marks all as read', async () => {
    renderPage()
    await waitFor(() => expect(screen.getByTestId('badge')).toHaveTextContent('1'))
    fireEvent.click(await screen.findByRole('button', { name: 'Mark all as read' }))
    await waitFor(() => expect(screen.getByTestId('badge')).toHaveTextContent('0'))
    expect(calls).toContain('POST /notifications/read-all')
  })

  it('shows the empty state', async () => {
    items = []
    renderPage()
    expect(await screen.findByText('No notifications yet.')).toBeInTheDocument()
  })

  it('shows an error state', async () => {
    apiFetchMock.mockRejectedValue(new Error('boom'))
    renderPage()
    expect(await screen.findByRole('alert', {}, { timeout: 5000 })).toHaveTextContent('Could not load notifications.')
  }, 10_000)

  it('builds the message text in German from type and names, not from the stored English message', async () => {
    items = [down, up, deployFailed, crashed, gitFailed, imageApplied, imageFailed, uptimeDown, uptimeUp]
    await i18n.changeLanguage('de')
    try {
      renderPage()
      expect(await screen.findByText('Umgebung "Staging" ist nicht erreichbar.')).toBeInTheDocument()
      expect(screen.getByText('Umgebung "Old box" ist wieder erreichbar.')).toBeInTheDocument()
      expect(screen.getByText('Deployment "web" ist fehlgeschlagen.')).toBeInTheDocument()
      expect(screen.getByText('Container "nginx" ist abgestürzt.')).toBeInTheDocument()
      expect(screen.getByText('Git-Auto-Update von "web" ist fehlgeschlagen.')).toBeInTheDocument()
      expect(screen.getByText('Image-Update für "web" wurde angewendet.')).toBeInTheDocument()
      expect(screen.getByText('Image-Update von "web" ist fehlgeschlagen.')).toBeInTheDocument()
      expect(screen.getByText('Uptime-Check von "web" meldet einen Ausfall.')).toBeInTheDocument()
      expect(screen.getByText('Uptime-Check von "web" ist wieder erfolgreich.')).toBeInTheDocument()
      expect(screen.queryByText('Staging is unreachable')).toBeNull()
    } finally {
      await i18n.changeLanguage('en')
    }
  })
})
