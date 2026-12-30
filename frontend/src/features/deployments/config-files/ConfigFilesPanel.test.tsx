import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../../shared/api/client.ts'
import { describeConfigError, languageFor } from './api.ts'
import { ConfigFilesPanel } from './ConfigFilesPanel.tsx'

const apiFetch = vi.fn()
vi.mock('../../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../../shared/api/client.ts')>()),
  apiFetch: (...args: unknown[]) => apiFetch(...args),
}))

afterEach(() => {
  cleanup()
  apiFetch.mockReset()
})

const BASE = '/hosts/h1/managed-deployments/d1/files'
const FILE = `${BASE}?path=conf%2Fapp.conf`
const tree = [
  { path: 'conf', directory: true, size: 0, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false },
  { path: 'conf/app.conf', directory: false, size: 5, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false },
  { path: 'repo/ro.txt', directory: false, size: 2, modifiedAt: '2026-10-01T10:00:00Z', readOnly: true },
]
const file = { path: 'conf/app.conf', content: 'a=1\n', size: 4, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false }
const backups = [{ id: 'b1', createdAt: '2026-10-01T09:00:00Z', size: 3 }]

type Handler = (init?: { method?: string; body?: unknown }) => unknown
function serve(overrides: Record<string, Handler> = {}) {
  apiFetch.mockImplementation((path: string, init?: { method?: string; body?: unknown }) => {
    const key = `${init?.method ?? 'GET'} ${path}`
    const h = overrides[key]
    if (h) {
      const r = h(init)
      return r instanceof Error ? Promise.reject(r) : Promise.resolve(r)
    }
    if (path === BASE) return Promise.resolve(tree)
    if (path === FILE) return Promise.resolve(file)
    if (path === `${BASE}/backups?path=conf%2Fapp.conf`) return Promise.resolve(backups)
    if (path === `${BASE}?path=repo%2Fro.txt`) return Promise.resolve({ ...file, path: 'repo/ro.txt', readOnly: true })
    if (path.startsWith(`${BASE}/backups`)) return Promise.resolve([])
    return Promise.reject(new ApiError(404, 'x', 'FILE_NOT_FOUND'))
  })
}

const renderPanel = (canWrite: boolean) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <ConfigFilesPanel hostId="h1" deploymentId="d1" canWrite={canWrite} />
    </QueryClientProvider>,
  )

describe('ConfigFilesPanel', () => {
  it('edits and saves a file, Save only enabled when dirty', async () => {
    const put = vi.fn(() => ({ ...file, content: 'a=2\n' }))
    serve({ [`PUT ${FILE}`]: put })
    renderPanel(true)
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    const editor = await screen.findByLabelText('Contents of conf/app.conf')
    const save = screen.getByRole('button', { name: 'Save' })
    expect(save).toBeDisabled()
    fireEvent.change(editor, { target: { value: 'a=2\n' } })
    expect(screen.getByText(/Unsaved changes/)).toBeInTheDocument()
    fireEvent.click(save)
    await waitFor(() => expect(put).toHaveBeenCalledWith({ method: 'PUT', body: { content: 'a=2\n' } }))
  })

  it('lists backups and restores one after confirming', async () => {
    const post = vi.fn(() => file)
    serve({ [`POST ${BASE}/restore?path=conf%2Fapp.conf`]: post })
    renderPanel(true)
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    fireEvent.click(await screen.findByRole('button', { name: /Restore backup from/ }))
    expect(post).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'Restore' }))
    await waitFor(() => expect(post).toHaveBeenCalledWith({ method: 'POST', body: { backupId: 'b1' } }))
  })

  it('shows a server path error inline when creating a file', async () => {
    serve({ [`PUT ${BASE}?path=..%2Fx`]: () => new ApiError(400, 'bad', 'INVALID_PATH') })
    renderPanel(true)
    fireEvent.click(await screen.findByRole('button', { name: 'New file' }))
    fireEvent.change(screen.getByLabelText('File path'), { target: { value: '../x' } })
    fireEvent.click(screen.getByRole('button', { name: 'Create' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('This path is not valid')
  })

  it('links the create error to the path input, outside its label', async () => {
    serve()
    renderPanel(true)
    fireEvent.click(await screen.findByRole('button', { name: 'New file' }))
    fireEvent.click(screen.getByRole('button', { name: 'Create' }))
    const alert = await screen.findByRole('alert')
    const input = screen.getByLabelText('File path')
    expect(alert.closest('label')).toBeNull()
    expect(input).toHaveAttribute('aria-invalid', 'true')
    expect(input.getAttribute('aria-describedby')).toContain(alert.id)
  })

  it('is read-only for viewers', async () => {
    serve()
    renderPanel(false)
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    expect(await screen.findByLabelText('Contents of conf/app.conf')).toHaveAttribute('readonly')
    expect(screen.queryByRole('button', { name: 'Save' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'New file' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Restore backup/ })).not.toBeInTheDocument()
  })

  it('is read-only for repo files even for operators', async () => {
    serve()
    renderPanel(true)
    fireEvent.click(await screen.findByRole('button', { name: /ro\.txt/ }))
    expect(await screen.findByLabelText('Contents of repo/ro.txt')).toHaveAttribute('readonly')
    expect(screen.queryByRole('button', { name: 'Save' })).not.toBeInTheDocument()
  })

  it('deletes a file after confirming', async () => {
    const del = vi.fn(() => undefined)
    serve({ [`DELETE ${FILE}`]: del })
    renderPanel(true)
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }))
    fireEvent.click(screen.getAllByRole('button', { name: 'Delete' }).at(-1)!)
    await waitFor(() => expect(del).toHaveBeenCalled())
  })

  describe('creating a file while the open one has unsaved edits', () => {
    const NEW = `${BASE}?path=new.conf`
    const created = { path: 'new.conf', content: '', size: 0, modifiedAt: '2026-10-01T11:00:00Z', readOnly: false }

    function serveCreate(put: () => unknown = () => created) {
      let done = false
      serve({
        [`GET ${BASE}`]: () => (done ? [...tree, { ...created, directory: false }] : tree),
        [`PUT ${NEW}`]: () => {
          done = true
          return put()
        },
        [`GET ${NEW}`]: () => created,
      })
    }

    const edit = async () => {
      fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
      fireEvent.change(await screen.findByLabelText('Contents of conf/app.conf'), { target: { value: 'a=2\n' } })
    }

    const createNewConf = () => {
      fireEvent.click(screen.getByRole('button', { name: 'New file' }))
      fireEvent.change(screen.getByLabelText('File path'), { target: { value: 'new.conf' } })
      fireEvent.click(screen.getByRole('button', { name: 'Create' }))
    }

    it('asks before discarding and keeps the edits when cancelled', async () => {
      serveCreate()
      renderPanel(true)
      await edit()
      createNewConf()
      expect(await screen.findByRole('dialog')).toHaveTextContent(
        'new.conf was created. conf/app.conf has unsaved changes. Discard them and open new.conf?',
      )
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      expect(screen.getByLabelText('Contents of conf/app.conf')).toHaveValue('a=2\n')
      expect(await screen.findByRole('button', { name: 'new.conf' })).toBeInTheDocument()
    })

    it('does not claim a creation when another existing file is chosen', async () => {
      serveCreate()
      renderPanel(true)
      await edit()
      fireEvent.click(screen.getByRole('button', { name: /ro\.txt/ }))
      const dialog = await screen.findByRole('dialog')
      expect(dialog).toHaveTextContent('conf/app.conf has unsaved changes. Discard them and open another file?')
      expect(dialog).not.toHaveTextContent('was created')
    })

    it('opens the new file after the discard is confirmed', async () => {
      serveCreate()
      renderPanel(true)
      await edit()
      createNewConf()
      fireEvent.click(await screen.findByRole('button', { name: 'Discard' }))
      expect(await screen.findByLabelText('Contents of new.conf')).toHaveValue('')
    })

    it('also asks for edits typed while the file is being created', async () => {
      let finish: (value: unknown) => void = () => {}
      serveCreate(() => new Promise((resolve) => (finish = resolve)))
      renderPanel(true)
      fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
      const editor = await screen.findByLabelText('Contents of conf/app.conf')
      createNewConf()
      await waitFor(() => expect(apiFetch).toHaveBeenCalledWith(NEW, expect.anything()))
      fireEvent.change(editor, { target: { value: 'a=2\n' } })
      finish(created)
      expect(await screen.findByRole('dialog')).toBeInTheDocument()
      expect(editor).toHaveValue('a=2\n')
    })
  })
})

describe('undoing a delete', () => {
  const RESTORE = `${BASE}/restore?path=conf%2Fapp.conf`
  const BACKUPS = `${BASE}/backups?path=conf%2Fapp.conf`

  const backup = (id: string) => ({ id, createdAt: '2026-10-01T11:00:00Z', size: 4 })

  /** A small stateful server: the deleted file is gone from the tree until restored or recreated. */
  function serveDeletable(overrides: Record<string, Handler> = {}) {
    const state = { exists: true, backups: [...backups] }
    const restore = vi.fn(() => {
      state.exists = true
      return { ...file, content: 'a=1\n', modifiedAt: '2026-10-01T12:00:00Z' }
    })
    serve({
      [`GET ${BASE}`]: () => (state.exists ? tree : tree.filter((e) => e.path !== file.path)),
      [`GET ${FILE}`]: () => (state.exists ? file : new ApiError(404, 'x', 'FILE_NOT_FOUND')),
      [`DELETE ${FILE}`]: () => {
        state.exists = false
        state.backups = [backup('new'), ...state.backups]
      },
      [`GET ${BACKUPS}`]: () => state.backups,
      [`POST ${RESTORE}`]: restore,
      ...overrides,
    })
    return { state, restore }
  }

  const deleteFile = async () => {
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }))
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Delete' }))
    return screen.findByRole('button', { name: 'Undo' })
  }
  const notice = () => screen.getByText((_, el) => el?.tagName === 'P' && el.textContent === 'conf/app.conf was deleted.')

  it('announces the deletion, focuses Undo, and restores the deleted content and reopens the file', async () => {
    const { restore } = serveDeletable()
    renderPanel(true)
    const undo = await deleteFile()
    expect(notice().closest('[role="status"]')).not.toBeNull()
    await waitFor(() => expect(undo).toHaveFocus())
    fireEvent.click(undo)
    expect(await screen.findByLabelText('Contents of conf/app.conf')).toHaveValue('a=1\n')
    expect(restore).toHaveBeenCalledWith({ method: 'POST', body: { backupId: 'new' } })
    expect(screen.queryByRole('button', { name: 'Undo' })).not.toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(document.activeElement).not.toBe(document.body)
  })

  it('restores only once when Undo is clicked twice', async () => {
    let finish: (v: unknown) => void = () => {}
    const post = vi.fn(() => new Promise((resolve) => (finish = resolve)))
    serveDeletable({ [`POST ${RESTORE}`]: post })
    renderPanel(true)
    const undo = await deleteFile()
    fireEvent.click(undo)
    fireEvent.click(undo)
    await waitFor(() => expect(post).toHaveBeenCalled())
    fireEvent.click(undo)
    finish(file)
    await waitFor(() => expect(screen.queryByRole('button', { name: /Undo|Restoring/ })).not.toBeInTheDocument())
    expect(post).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['no backup exists', { [`GET ${BACKUPS}`]: () => [] }, /no backup of this file/i],
    ['the user is not allowed', { [`POST ${RESTORE}`]: () => new ApiError(403, 'x') }, /not allowed/i],
    ['a run is in progress', { [`POST ${RESTORE}`]: () => new ApiError(409, 'x', 'DEPLOYMENT_IN_PROGRESS') }, /run is already in progress/i],
    ['the backup is gone', { [`POST ${RESTORE}`]: () => new ApiError(404, 'x', 'BACKUP_NOT_FOUND') }, /backup no longer exists/i],
  ])('keeps the notice and explains when %s', async (_, overrides, message) => {
    serveDeletable(overrides)
    renderPanel(true)
    const undo = await deleteFile()
    fireEvent.click(undo)
    expect(await screen.findByRole('alert')).toHaveTextContent(message)
    expect(notice()).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Undo' })).toHaveFocus()
  })

  it('asks before replacing a file created again at the same path', async () => {
    const { state, restore } = serveDeletable()
    renderPanel(true)
    const undo = await deleteFile()
    state.exists = true
    fireEvent.click(undo)
    const dialog = await screen.findByRole('dialog')
    expect(dialog).toHaveTextContent('conf/app.conf exists again')
    expect(dialog).not.toHaveTextContent('Unsaved changes are lost')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    expect(restore).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Replace' }))
    await waitFor(() => expect(restore).toHaveBeenCalledTimes(1))
  })

  it('also asks when the file at the same path cannot be shown as text', async () => {
    let binary = false
    const { restore } = serveDeletable({
      [`GET ${FILE}`]: () => (binary ? new ApiError(400, 'x', 'NOT_TEXT') : file),
    })
    renderPanel(true)
    const undo = await deleteFile()
    binary = true
    fireEvent.click(undo)
    expect(await screen.findByRole('dialog')).toHaveTextContent('exists again')
    expect(restore).not.toHaveBeenCalled()
  })

  it('warns that unsaved edits of the recreated, open file are lost', async () => {
    const server: { state?: { exists: boolean } } = {}
    server.state = serveDeletable({
      [`PUT ${FILE}`]: () => {
        server.state!.exists = true
        return { ...file, content: '' }
      },
    }).state
    renderPanel(true)
    const undo = await deleteFile()
    fireEvent.click(screen.getByRole('button', { name: 'New file' }))
    fireEvent.change(screen.getByLabelText('File path'), { target: { value: 'conf/app.conf' } })
    fireEvent.click(screen.getByRole('button', { name: 'Create' }))
    fireEvent.change(await screen.findByLabelText('Contents of conf/app.conf'), { target: { value: 'mine' } })
    fireEvent.click(undo)
    expect(await screen.findByRole('dialog')).toHaveTextContent('Unsaved changes are lost')
  })

  it('asks before replacing unsaved edits of a recreated file that was deleted again elsewhere', async () => {
    // Like the server, reads answer with the restored file (and its new timestamp) once it was restored.
    let current = file
    const restore = vi.fn(() => {
      state.exists = true
      current = { ...file, modifiedAt: '2026-10-01T12:00:00Z' }
      return current
    })
    const { state } = serveDeletable({
      [`GET ${FILE}`]: () => (state.exists ? current : new ApiError(404, 'x', 'FILE_NOT_FOUND')),
      [`POST ${RESTORE}`]: restore,
    })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(
      <QueryClientProvider client={client}>
        <ConfigFilesPanel hostId="h1" deploymentId="d1" canWrite />
      </QueryClientProvider>,
    )
    const undo = await deleteFile()
    state.exists = true
    await act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] }))
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    const editor = await screen.findByLabelText('Contents of conf/app.conf')
    fireEvent.change(editor, { target: { value: 'typed' } })
    state.exists = false
    await act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] }))
    await screen.findByText(/no longer exists on the server/i)

    fireEvent.click(undo)
    const dialog = await screen.findByRole('dialog')
    expect(dialog).toHaveTextContent(/unsaved changes/i)
    expect(dialog).not.toHaveTextContent(/exists again/i)
    expect(restore).not.toHaveBeenCalled()
    expect(editor).toHaveValue('typed')

    fireEvent.click(within(dialog).getByRole('button', { name: 'Restore' }))
    await waitFor(() => expect(screen.getByLabelText('Contents of conf/app.conf')).toHaveValue('a=1\n'))
    expect(restore).toHaveBeenCalledTimes(1)
  })

  it('asks before leaving another file that has unsaved edits', async () => {
    const other = `${BASE}?path=repo%2Fro.txt`
    const { restore } = serveDeletable({ [`GET ${other}`]: () => ({ ...file, path: 'repo/ro.txt' }) })
    renderPanel(true)
    const undo = await deleteFile()
    fireEvent.click(screen.getByRole('button', { name: /ro\.txt/ }))
    fireEvent.change(await screen.findByLabelText('Contents of repo/ro.txt'), { target: { value: 'mine' } })
    fireEvent.click(undo)
    const dialog = await screen.findByRole('dialog')
    expect(restore).toHaveBeenCalled()
    expect(dialog).toHaveTextContent('conf/app.conf was restored. repo/ro.txt has unsaved changes.')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    expect(screen.getByLabelText('Contents of repo/ro.txt')).toHaveValue('mine')
  })

  it('restores the backup of the deletion, not one written afterwards', async () => {
    const { state, restore } = serveDeletable()
    renderPanel(true)
    const undo = await deleteFile()
    state.backups = [backup('later'), ...state.backups]
    fireEvent.click(undo)
    await waitFor(() => expect(restore).toHaveBeenCalledWith({ method: 'POST', body: { backupId: 'new' } }))
  })

  /** The backup list answers until the deletion, fails once right after it, then answers with `after`. */
  const failingListAfterDelete = (after: string[]) => {
    let calls = 0
    return serveDeletable({
      [`GET ${BACKUPS}`]: () => {
        calls += 1
        if (calls === 1) return backups
        if (calls === 2) return new ApiError(500, 'x')
        return [...after.map(backup), ...backups]
      },
    })
  }

  it('finds the backup of the deletion later when the list could not be read right after it', async () => {
    const { restore } = failingListAfterDelete(['new'])
    renderPanel(true)
    fireEvent.click(await deleteFile())
    await waitFor(() => expect(restore).toHaveBeenCalledWith({ method: 'POST', body: { backupId: 'new' } }))
  })

  it('restores nothing when it cannot tell which backup belongs to the deletion', async () => {
    const { restore } = failingListAfterDelete(['later', 'new'])
    renderPanel(true)
    fireEvent.click(await deleteFile())
    expect(await screen.findByRole('alert')).toHaveTextContent(/could not tell which backup/i)
    expect(restore).not.toHaveBeenCalled()
  })

  const recreateAndConfirmReplace = async (state: { exists: boolean }) => {
    const undo = await deleteFile()
    state.exists = true
    fireEvent.click(undo)
    const dialog = await screen.findByRole('dialog')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Replace' }))
    return dialog
  }

  it('keeps the Replace dialog open while restoring, so nothing can be typed meanwhile', async () => {
    let finish: (v: unknown) => void = () => {}
    const { state } = serveDeletable({ [`POST ${RESTORE}`]: () => new Promise((resolve) => (finish = resolve)) })
    renderPanel(true)
    const dialog = await recreateAndConfirmReplace(state)
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Replace' })).toBeDisabled())
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    expect(screen.getByRole('dialog')).toBeInTheDocument()
    finish({ ...file, modifiedAt: '2026-10-01T12:00:00Z' })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('shows a failed replacement in the dialog', async () => {
    const { state } = serveDeletable({ [`POST ${RESTORE}`]: () => new ApiError(403, 'x') })
    renderPanel(true)
    const dialog = await recreateAndConfirmReplace(state)
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(/not allowed/i)
  })

  it('protects edits typed after the content was replaced, while the lists still reload', async () => {
    let restored = false
    const other = `${BASE}?path=repo%2Fro.txt`
    const server = serveDeletable({
      [`GET ${BASE}`]: () => (restored ? new Promise(() => {}) : tree),
      [`GET ${FILE}`]: () => {
        if (restored) return { ...file, content: 'back', modifiedAt: '2026-10-01T12:00:00Z' }
        return server.state.exists ? file : new ApiError(404, 'x', 'FILE_NOT_FOUND')
      },
      [`GET ${other}`]: () => ({ ...file, path: 'repo/ro.txt' }),
      [`PUT ${FILE}`]: () => {
        server.state.exists = true
        return { ...file, content: '' }
      },
      [`POST ${RESTORE}`]: () => {
        restored = true
        return { ...file, content: 'back', modifiedAt: '2026-10-01T12:00:00Z' }
      },
    })
    renderPanel(true)
    const undo = await deleteFile()
    fireEvent.click(screen.getByRole('button', { name: 'New file' }))
    fireEvent.change(screen.getByLabelText('File path'), { target: { value: 'conf/app.conf' } })
    fireEvent.click(screen.getByRole('button', { name: 'Create' }))
    fireEvent.change(await screen.findByLabelText('Contents of conf/app.conf'), { target: { value: 'mine' } })
    fireEvent.click(undo)
    fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Replace' }))
    await waitFor(() => expect(screen.getByLabelText('Contents of conf/app.conf')).toHaveValue('back'))
    fireEvent.change(screen.getByLabelText('Contents of conf/app.conf'), { target: { value: 'typed later' } })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    fireEvent.click(screen.getByRole('button', { name: /ro\.txt/ }))
    expect(await screen.findByRole('dialog')).toHaveTextContent('has unsaved changes')
  })

  it('offers no Undo once the access is view-only, but lets the notice be dismissed', async () => {
    serveDeletable()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const panel = (canWrite: boolean) => (
      <QueryClientProvider client={client}>
        <ConfigFilesPanel hostId="h1" deploymentId="d1" canWrite={canWrite} />
      </QueryClientProvider>
    )
    const view = render(panel(true))
    await deleteFile()
    view.rerender(panel(false))
    expect(screen.queryByRole('button', { name: 'Undo' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Dismiss' })).toBeInTheDocument()
  })

  it('announces the restored file and removes the message after a while', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      serveDeletable()
      renderPanel(true)
      fireEvent.click(await deleteFile())
      await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('conf/app.conf was restored.'))
      await act(() => vi.advanceTimersByTimeAsync(10_000))
      expect(screen.getByRole('status')).toBeEmptyDOMElement()
    } finally {
      vi.useRealTimers()
    }
  })

  it('removes the notice when dismissed, without restoring', async () => {
    const { restore } = serveDeletable()
    renderPanel(true)
    await deleteFile()
    fireEvent.click(screen.getByRole('button', { name: 'Dismiss' }))
    expect(screen.queryByRole('button', { name: 'Undo' })).not.toBeInTheDocument()
    expect(restore).not.toHaveBeenCalled()
    expect(document.activeElement).not.toBe(document.body)
  })

  it('replaces the notice when another file is deleted', async () => {
    const other = `${BASE}?path=repo%2Fro.txt`
    serveDeletable({ [`GET ${other}`]: () => ({ ...file, path: 'repo/ro.txt' }), [`DELETE ${other}`]: () => undefined })
    renderPanel(true)
    await deleteFile()
    fireEvent.click(screen.getByRole('button', { name: /ro\.txt/ }))
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }))
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Delete' }))
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('repo/ro.txt was deleted.'))
    expect(screen.getAllByRole('button', { name: 'Undo' })).toHaveLength(1)
  })
})

describe('languageFor', () => {
  it('maps extensions, falls back to plaintext', () => {
    expect(languageFor('a/b.json')).toBe('json')
    expect(languageFor('nginx.conf')).toBe('ini')
    expect(languageFor('a.yaml')).toBe('plaintext')
    expect(languageFor('Makefile')).toBe('plaintext')
  })
})

describe('describeConfigError', () => {
  it('explains a refused change while a run is in progress', () => {
    const message = describeConfigError(new ApiError(409, 'busy', 'DEPLOYMENT_IN_PROGRESS'), 'fallback')
    expect(message).toMatch(/run is already in progress/i)
  })

  it('explains that env-like files need operate access instead of a generic refusal', () => {
    const message = describeConfigError(new ApiError(403, 'forbidden', 'ENV_FILE_RESTRICTED'), 'fallback')
    expect(message).toMatch(/secrets/i)
    expect(message).toMatch(/operate access/i)
    expect(message).not.toMatch(/not allowed/i)
  })
})

describe('ConfigFilesPanel env-like files', () => {
  it('shows the env-file explanation to a viewer who opens a secret file', async () => {
    const envEntry = { path: 'db.env', directory: false, size: 4, modifiedAt: '2026-10-01T10:00:00Z', readOnly: false }
    serve({
      [`GET ${BASE}`]: () => [...tree, envEntry],
      [`GET ${BASE}?path=db.env`]: () => new ApiError(403, 'forbidden', 'ENV_FILE_RESTRICTED'),
    })
    renderPanel(false)
    fireEvent.click(await screen.findByRole('button', { name: 'db.env' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/operate access/i)
  })
})

describe('ConfigFilesPanel after a failed background refetch', () => {
  const NOTICE = /could not refresh/i
  const GONE = /no longer exists on the server/i
  const EDITOR = 'Contents of conf/app.conf'
  const BACKUPS = `${BASE}/backups?path=conf%2Fapp.conf`
  const gateway = () => new ApiError(502, 'bad gateway')
  const notFound = () => new ApiError(404, 'x', 'FILE_NOT_FOUND')

  async function open(initial: Record<string, Handler> = {}) {
    const answers: Record<string, unknown> = { [BASE]: tree, [FILE]: file, [BACKUPS]: backups }
    serve({ ...Object.fromEntries([BASE, FILE, BACKUPS].map((p) => [`GET ${p}`, () => answers[p]])), ...initial })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(
      <QueryClientProvider client={client}>
        <ConfigFilesPanel hostId="h1" deploymentId="d1" canWrite />
      </QueryClientProvider>,
    )
    fireEvent.click(await screen.findByRole('button', { name: 'app.conf' }))
    const editor = await screen.findByLabelText(EDITOR)
    await screen.findByRole('list', { name: 'Backups' })
    return { answers, editor, refetch: () => act(() => client.refetchQueries({ queryKey: ['hosts', 'h1'] })) }
  }

  it('keeps tree, draft and backups with one notice that Retry clears', async () => {
    const { answers, editor, refetch } = await open()
    fireEvent.change(editor, { target: { value: 'typed' } })
    answers[BASE] = gateway()
    answers[FILE] = gateway()
    answers[BACKUPS] = gateway()
    await refetch()

    expect(await screen.findAllByText(NOTICE)).toHaveLength(1)
    expect(screen.getByLabelText(EDITOR)).toBe(editor)
    expect(editor).toHaveValue('typed')
    expect(screen.getByRole('list', { name: 'Files' })).toBeInTheDocument()
    expect(screen.getByRole('list', { name: 'Backups' })).toBeInTheDocument()

    answers[BASE] = tree
    answers[FILE] = file
    answers[BACKUPS] = backups
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    await waitFor(() => expect(screen.queryByText(NOTICE)).not.toBeInTheDocument())
    expect(editor).toHaveValue('typed')
  })

  it('keeps the unsaved text of a file that was deleted elsewhere, also when it was the only one', async () => {
    const { answers, editor, refetch } = await open()
    fireEvent.change(editor, { target: { value: 'typed' } })
    answers[BASE] = []
    answers[FILE] = notFound()
    await refetch()

    expect(await screen.findByText(GONE)).toBeInTheDocument()
    expect(screen.getByLabelText(EDITOR)).toBe(editor)
    expect(editor).toHaveValue('typed')
    expect(screen.queryByRole('button', { name: 'Delete' })).not.toBeInTheDocument()
    // Typing back the old content must not throw the editor away: the file is still gone.
    fireEvent.change(editor, { target: { value: file.content } })
    expect(screen.getByLabelText(EDITOR)).toBe(editor)
    expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled()
  })

  it('replaces an untouched editor when the file was deleted elsewhere', async () => {
    const { answers, refetch } = await open()
    answers[FILE] = notFound()
    await refetch()
    expect(await screen.findByRole('alert')).toHaveTextContent('no longer exists')
    expect(screen.queryByLabelText(EDITOR)).not.toBeInTheDocument()
  })

  it('replaces the editor when access to the file is revoked', async () => {
    const { answers, editor, refetch } = await open()
    fireEvent.change(editor, { target: { value: 'typed' } })
    answers[FILE] = new ApiError(403, 'forbidden', 'FORBIDDEN')
    await refetch()
    await waitFor(() => expect(screen.queryByLabelText(EDITOR)).not.toBeInTheDocument())
  })

  it.each(['save', 'restore'])('shows the new text, and edits from it, when the refetch after a %s fails', async (action) => {
    const written = { ...file, content: 'new=1', modifiedAt: '2026-10-02T10:00:00Z' }
    let answers: Record<string, unknown> = {}
    const write = () => {
      answers[FILE] = gateway()
      return written
    }
    const opened = await open({ [`PUT ${FILE}`]: write, [`POST ${BASE}/restore?path=conf%2Fapp.conf`]: write })
    answers = opened.answers
    if (action === 'save') {
      fireEvent.change(opened.editor, { target: { value: 'new=1' } })
      fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    } else {
      fireEvent.click(screen.getByRole('button', { name: /Restore backup from/ }))
      fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Restore' }))
    }

    expect(await screen.findByText(NOTICE)).toBeInTheDocument()
    await waitFor(() => expect(screen.getByLabelText(EDITOR)).toHaveValue('new=1'))
    expect(screen.queryByText(/Unsaved changes/)).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Save' })).toBeDisabled()
    // Nothing is left to discard, so another file opens without a question.
    fireEvent.click(screen.getByRole('button', { name: /ro\.txt/ }))
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })
})
