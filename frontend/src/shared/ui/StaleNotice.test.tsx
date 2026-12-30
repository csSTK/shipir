import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../api/client.ts'
import { blockingError } from './blockingError.ts'
import { StaleNotice } from './StaleNotice.tsx'

afterEach(cleanup)

const gateway = new ApiError(502, 'bad gateway')

describe('blockingError', () => {
  it('blocks on any error while there is no data', () => {
    expect(blockingError({ error: gateway, data: undefined })).toBe(gateway)
  })

  it('keeps cached data for a failed refetch', () => {
    expect(blockingError({ error: gateway, data: {} })).toBeNull()
    expect(blockingError({ error: new TypeError('offline'), data: {} })).toBeNull()
  })

  it.each([403, 404])('blocks on a %i even with cached data', (status) => {
    const error = new ApiError(status, 'x')
    expect(blockingError({ error, data: {} })).toBe(error)
  })
})

describe('StaleNotice', () => {
  const query = (error: Error | null, data: unknown = {}, isFetching = false) => ({ error, data, isFetching, refetch: vi.fn() })
  const liveRegion = (container: HTMLElement) => container.querySelector('[aria-live="polite"]')!

  it('keeps an empty live region while the data is fresh', () => {
    const { container } = render(<StaleNotice query={query(null)} />)
    expect(liveRegion(container)).toBeEmptyDOMElement()
  })

  it('announces stale data in the same region and retries on request', () => {
    const view = render(<StaleNotice query={query(null)} />)
    const region = liveRegion(view.container)
    const failed = query(gateway)
    view.rerender(<StaleNotice query={failed} />)
    expect(liveRegion(view.container)).toBe(region)
    expect(region).toHaveTextContent(/could not refresh/i)
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    expect(failed.refetch).toHaveBeenCalledOnce()
  })

  it('does not take the focus', () => {
    render(<StaleNotice query={query(gateway)} />)
    expect(document.body).toHaveFocus()
  })

  it('stays silent when the error replaces the content', () => {
    const { container } = render(<StaleNotice query={{ error: gateway, data: undefined, isFetching: false, refetch: vi.fn() }} />)
    expect(liveRegion(container)).toBeEmptyDOMElement()
  })

  /** A query whose refetch stays pending until `settle` is called, like TanStack's (resolves with the result). */
  function retryable() {
    let settle: () => Promise<void> = async () => {}
    const refetch = vi.fn(() => {
      const result = new Promise<{ isError: boolean }>((resolve) => {
        settle = () => act(async () => resolve({ isError: true }))
      })
      return result
    })
    return { refetch, settle: () => settle() }
  }

  it('leaves the text alone during automatic refetches after a failed retry', async () => {
    const { refetch, settle } = retryable()
    const at = (isFetching: boolean) => ({ ...query(gateway, {}, isFetching), refetch })
    const view = render(<StaleNotice query={at(false)} />)
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    view.rerender(<StaleNotice query={at(true)} />)
    await settle()
    view.rerender(<StaleNotice query={at(false)} />)
    expect(liveRegion(view.container)).toHaveTextContent('Still could not refresh')

    view.rerender(<StaleNotice query={at(true)} />)
    expect(liveRegion(view.container)).toHaveTextContent('Still could not refresh')
    expect(liveRegion(view.container)).not.toHaveTextContent('Trying again')
  })

  it('shows progress while retrying without losing focus, then says it failed again', async () => {
    const { refetch, settle } = retryable()
    const view = render(<StaleNotice query={{ ...query(gateway), refetch }} />)
    const retry = screen.getByRole('button', { name: 'Retry' })
    retry.focus()
    fireEvent.click(retry)

    const pending = query(gateway, {}, true)
    view.rerender(<StaleNotice query={pending} />)
    expect(retry).toHaveAttribute('aria-busy', 'true')
    expect(retry).toHaveFocus()
    expect(liveRegion(view.container)).toHaveTextContent('Trying again')
    fireEvent.click(retry)
    expect(pending.refetch).not.toHaveBeenCalled()

    await settle()
    view.rerender(<StaleNotice query={query(gateway)} />)
    expect(retry).not.toHaveAttribute('aria-busy')
    expect(retry).toHaveFocus()
    expect(liveRegion(view.container)).toHaveTextContent('Still could not refresh')
  })

  it('keeps the first text through automatic refetches and forgets a retry after success', () => {
    const view = render(<StaleNotice query={query(gateway)} />)
    view.rerender(<StaleNotice query={query(gateway, {}, true)} />)
    expect(liveRegion(view.container)).toHaveTextContent('Could not refresh.')
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
    view.rerender(<StaleNotice query={query(null)} />)
    view.rerender(<StaleNotice query={query(gateway)} />)
    expect(liveRegion(view.container)).not.toHaveTextContent('Still')
  })
})
