import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { QueryClientProvider } from '@tanstack/react-query'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { queryClient } from '../../app/queryClient.ts'
import { ApiError, apiFetch } from '../../shared/api/client.ts'
import { LoginPage } from './LoginPage.tsx'
import { PasswordResetPage } from './PasswordResetPage.tsx'

vi.mock('../../shared/api/client.ts', async (importActual) => ({
  ...(await importActual<typeof import('../../shared/api/client.ts')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const GOOD = 'Abcdefghijklm1!'

function renderLogin() {
  return render(
    <QueryClientProvider client={queryClient}>
      <LoginPage />
    </QueryClientProvider>,
  )
}
const type = (label: string | RegExp, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } })

async function openStepTwo() {
  renderLogin()
  fireEvent.click(await screen.findByRole('button', { name: /forgot password/i }))
  type('Username', 'admin')
  apiFetchMock.mockResolvedValueOnce(undefined)
  fireEvent.click(screen.getByRole('button', { name: /request code/i }))
  await screen.findByLabelText(/code/i)
}
const confirm = () => screen.getByRole('button', { name: /reset password/i })
function fillStepTwo(code = '123456') {
  type(/Reset code/i, code)
  type('New password', GOOD)
  type('Confirm new password', GOOD)
}

beforeEach(() => queryClient.clear())
afterEach(() => {
  cleanup()
  vi.resetAllMocks()
})

describe('password reset', () => {
  it('opens the username step from the login page and goes back', async () => {
    renderLogin()
    fireEvent.click(await screen.findByRole('button', { name: /forgot password/i }))
    expect(screen.getByRole('heading', { name: /reset your password/i })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: /back to sign in/i }))
    expect(screen.getByRole('heading', { name: /sign in to shipir/i })).toBeInTheDocument()
  })

  it('shows a neutral message and moves to the code step after requesting', async () => {
    await openStepTwo()
    expect(apiFetchMock).toHaveBeenCalledWith('/auth/password-reset/request', {
      method: 'POST',
      body: { username: 'admin' },
    })
    expect(screen.getByText('If the account exists, a code has been issued.')).toBeInTheDocument()
    expect(screen.getByLabelText(/Reset code/i)).toHaveAttribute('autocomplete', 'one-time-code')
    expect(screen.getByLabelText(/Reset code/i)).not.toHaveAttribute('inputmode', 'numeric')
  })

  it('marks each password rule with a 16px icon hidden from assistive tech and states it as text', async () => {
    await openStepTwo()
    const li = screen.getByText(/uppercase/i).closest('li') as HTMLElement
    const icon = li.querySelector('svg')
    expect(icon).toHaveAttribute('aria-hidden', 'true')
    expect(icon).toHaveAttribute('width', '16')
    expect(within(li).getByText('Not met')).toBeInTheDocument()
    expect(li.textContent).not.toMatch(/[\u2713\u25CB]/)

    fireEvent.change(screen.getByLabelText('New password'), { target: { value: GOOD } })
    expect(within(li).getByText('Met')).toBeInTheDocument()
  })

  it('disables the request button while pending', async () => {
    renderLogin()
    fireEvent.click(await screen.findByRole('button', { name: /forgot password/i }))
    type('Username', 'admin')
    apiFetchMock.mockReturnValue(new Promise(() => {}))
    fireEvent.click(screen.getByRole('button', { name: /request code/i }))
    await waitFor(() => expect(screen.getByRole('button', { name: /requesting/i })).toBeDisabled())
  })

  it('keeps reset disabled until code and password rules pass', async () => {
    await openStepTwo()
    expect(confirm()).toBeDisabled()
    fillStepTwo('   ')
    expect(confirm()).toBeDisabled()
    type(/Reset code/i, '123456')
    expect(confirm()).toBeEnabled()
    type('Confirm new password', GOOD + 'x')
    expect(confirm()).toBeDisabled()
  })

  it('disables reset while the confirmation is pending', async () => {
    await openStepTwo()
    fillStepTwo()
    apiFetchMock.mockReturnValue(new Promise(() => {}))
    fireEvent.click(confirm())
    await waitFor(() => expect(screen.getByRole('button', { name: /resetting/i })).toBeDisabled())
  })

  it('shows an inline error with a new-code action for INVALID_RESET_CODE', async () => {
    await openStepTwo()
    fillStepTwo()
    apiFetchMock.mockRejectedValueOnce(new ApiError(400, 'bad', 'INVALID_RESET_CODE'))
    fireEvent.click(confirm())
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent(/invalid or expired/i)
    const code = screen.getByLabelText('Reset code')
    expect(code).toHaveAttribute('aria-describedby', alert.id)
    expect(code).toHaveAttribute('aria-invalid', 'true')
    expect(screen.getByLabelText('New password')).not.toHaveAttribute('aria-invalid')
    expect(apiFetchMock).toHaveBeenLastCalledWith('/auth/password-reset/confirm', {
      method: 'POST',
      body: { username: 'admin', code: '123456', newPassword: GOOD },
    })

    fireEvent.click(screen.getByRole('button', { name: /request a new code/i }))
    expect(screen.getByRole('button', { name: /request code/i })).toBeInTheDocument()
  })

  it('sends a pasted 43-character base64url code trimmed of spaces and the username trimmed', async () => {
    const token = 'Ab3_-xYz'.repeat(5) + 'Ab3'
    expect(token).toHaveLength(43)
    renderLogin()
    fireEvent.click(await screen.findByRole('button', { name: /forgot password/i }))
    type('Username', '  admin  ')
    apiFetchMock.mockResolvedValueOnce(undefined)
    fireEvent.click(screen.getByRole('button', { name: /request code/i }))
    await screen.findByLabelText(/reset code/i)
    fillStepTwo(`  ${token}  `)
    apiFetchMock.mockResolvedValueOnce(undefined)
    fireEvent.click(confirm())
    await screen.findByRole('heading', { name: /sign in to shipir/i })
    expect(apiFetchMock).toHaveBeenLastCalledWith('/auth/password-reset/confirm', {
      method: 'POST',
      body: { username: 'admin', code: token, newPassword: GOOD },
    })
  })

  it('lists violations for PASSWORD_POLICY', async () => {
    await openStepTwo()
    fillStepTwo()
    apiFetchMock.mockRejectedValueOnce(
      new ApiError(400, 'x', 'PASSWORD_POLICY', ['MISSING_SYMBOL']),
    )
    fireEvent.click(confirm())
    const message = await screen.findByText('The password needs a symbol.')
    const next = screen.getByLabelText('New password')
    expect(next).toHaveAttribute('aria-describedby', message.closest('[role="alert"]')?.id)
    expect(next).toHaveAttribute('aria-invalid', 'true')
    expect(screen.getByLabelText('Reset code')).not.toHaveAttribute('aria-invalid')
  })

  it('returns to login with a success notice after a reset', async () => {
    await openStepTwo()
    fillStepTwo()
    apiFetchMock.mockResolvedValueOnce(undefined)
    fireEvent.click(confirm())
    expect(await screen.findByRole('heading', { name: /sign in to shipir/i })).toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent(/password was reset/i)
  })
})

describe('password reset throttling', () => {
  it('shows the wait from Retry-After when a code request is throttled', async () => {
    renderLogin()
    fireEvent.click(await screen.findByRole('button', { name: /forgot password/i }))
    type('Username', 'admin')
    apiFetchMock.mockRejectedValueOnce(new ApiError(429, 'x', 'TOO_MANY_ATTEMPTS', undefined, undefined, 42))
    fireEvent.click(screen.getByRole('button', { name: /request code/i }))
    expect(await screen.findByText('Too many attempts, try again in 42 seconds.')).toBeInTheDocument()
    expect(screen.getByLabelText('Username')).not.toHaveAttribute('aria-invalid')
  })

  it('shows the wait from Retry-After when the code confirmation is throttled', async () => {
    await openStepTwo()
    fillStepTwo()
    apiFetchMock.mockRejectedValueOnce(new ApiError(429, 'x', 'TOO_MANY_ATTEMPTS', undefined, undefined, 60))
    fireEvent.click(confirm())
    expect(await screen.findByText('Too many attempts, try again in 60 seconds.')).toBeInTheDocument()
  })
})

describe('password reset unavailable', () => {
  const ADMIN_NOTICE = /ask an administrator/i

  it('shows the ask-an-administrator message and no form when the server reports it unavailable', async () => {
    apiFetchMock.mockImplementation((path: string) =>
      path === '/auth/password-reset' ? Promise.resolve({ available: false }) : Promise.reject(new ApiError(401, 'no')),
    )
    render(
      <QueryClientProvider client={queryClient}>
        <PasswordResetPage onBack={() => {}} onDone={() => {}} />
      </QueryClientProvider>,
    )
    expect(await screen.findByText(ADMIN_NOTICE)).toHaveTextContent(/under users/i)
    expect(screen.queryByLabelText('Username')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /request code/i })).not.toBeInTheDocument()
  })

  it('shows the same message instead of a generic error when requesting a code answers 404', async () => {
    renderLogin()
    fireEvent.click(await screen.findByRole('button', { name: /forgot password/i }))
    type('Username', 'admin')
    apiFetchMock.mockRejectedValueOnce(new ApiError(404, 'not found'))
    fireEvent.click(screen.getByRole('button', { name: /request code/i }))
    expect(await screen.findByText(ADMIN_NOTICE)).toBeInTheDocument()
    expect(screen.queryByText(/could not request a code/i)).not.toBeInTheDocument()
    expect(screen.getByRole('heading', { name: /reset your password/i })).toHaveFocus()
    fireEvent.click(screen.getByRole('button', { name: /back to sign in/i }))
    expect(screen.getByRole('heading', { name: /sign in to shipir/i })).toBeInTheDocument()
  })

  it('shows the same message instead of a generic error when confirming answers 404', async () => {
    await openStepTwo()
    fillStepTwo()
    apiFetchMock.mockRejectedValueOnce(new ApiError(404, 'not found'))
    fireEvent.click(confirm())
    expect(await screen.findByText(ADMIN_NOTICE)).toBeInTheDocument()
    expect(screen.queryByText(/could not reset the password/i)).not.toBeInTheDocument()
  })
})
