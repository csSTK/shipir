import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../../shared/api/client.ts'
import { LoginPage } from './LoginPage.tsx'

vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

afterEach(() => {
  cleanup()
  vi.resetAllMocks()
})

function renderLogin(resetAvailable: boolean | 'error') {
  apiFetchMock.mockImplementation((path: string) => {
    if (path === '/auth/password-reset') {
      return resetAvailable === 'error'
        ? Promise.reject(new ApiError(500, 'boom'))
        : Promise.resolve({ available: resetAvailable })
    }
    return Promise.reject(new ApiError(401, 'no'))
  })
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <LoginPage />
    </QueryClientProvider>,
  )
}

describe('LoginPage forgot-password link', () => {
  it('does not render the link when password reset is unavailable', async () => {
    renderLogin(false)
    await screen.findByLabelText('Username')
    expect(apiFetchMock).toHaveBeenCalledWith('/auth/password-reset')
    expect(screen.queryByRole('button', { name: /forgot password/i })).not.toBeInTheDocument()
  })

  it('renders the link when password reset is available', async () => {
    renderLogin(true)
    expect(await screen.findByRole('button', { name: /forgot password/i })).toBeInTheDocument()
  })

  it('keeps the link when availability cannot be determined', async () => {
    renderLogin('error')
    expect(await screen.findByRole('button', { name: /forgot password/i })).toBeInTheDocument()
  })
})

describe('LoginPage while availability loads', () => {
  it('shows the link right away so the card does not jump', async () => {
    apiFetchMock.mockImplementation((path: string) =>
      path === '/auth/password-reset' ? new Promise(() => {}) : Promise.reject(new ApiError(401, 'no')),
    )
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <LoginPage />
      </QueryClientProvider>,
    )
    expect(await screen.findByRole('button', { name: /forgot password/i })).toBeInTheDocument()
  })
})

describe('LoginPage after a rejected sign-in', () => {
  it('puts keyboard focus back on the emptied password field once it is enabled again', async () => {
    renderLogin(false)
    fireEvent.change(await screen.findByLabelText('Username'), { target: { value: 'admin' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'wrong' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByText('Invalid username or password.')).toBeInTheDocument()
    const password = screen.getByLabelText('Password')
    await waitFor(() => expect(password).toBeEnabled())
    expect(password).toHaveValue('')
    expect(password).toHaveFocus()
  })
})
