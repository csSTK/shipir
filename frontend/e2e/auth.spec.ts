import { expect, test } from './fixtures/api.ts'

const admin = { username: 'admin', role: 'ADMIN', setupRequired: false }

test('signs in and out', async ({ page, api }) => {
  api.mock('GET', '/api/auth/me', { status: 401 })
  api.mock('POST', '/api/auth/login', { body: admin })
  api.mock('GET', '/api/hosts/overview', { body: [] })
  await page.goto('/')

  await page.getByLabel('Username').fill('admin')
  await page.getByLabel('Password').fill('correct horse')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('link', { name: 'Shipir' })).toBeVisible()

  api.mock('POST', '/api/auth/logout', { status: 204 })
  await page.getByRole('button', { name: /admin/ }).click()
  await page.getByRole('menuitem', { name: 'Sign out' }).click()
  await expect(page.getByLabel('Username')).toBeVisible()
})

test('shows a generic error for a wrong password and keeps the username', async ({ page, api }) => {
  api.mock('GET', '/api/auth/me', { status: 401 })
  api.mock('POST', '/api/auth/login', { status: 401, body: { code: 'INVALID_CREDENTIALS' } })
  await page.goto('/')

  await page.getByLabel('Username').fill('admin')
  await page.getByLabel('Password').fill('wrong')
  await page.getByRole('button', { name: 'Sign in' }).click()

  await expect(page.getByRole('alert')).toHaveText('Invalid username or password.')
  await expect(page.getByLabel('Username')).toHaveValue('admin')
})

test('returns keyboard focus to the password field after a wrong password', async ({ page, api }) => {
  api.mock('GET', '/api/auth/me', { status: 401 })
  api.mock('POST', '/api/auth/login', { status: 401, body: { code: 'INVALID_CREDENTIALS' } })
  await page.goto('/')

  await page.getByLabel('Username').fill('admin')
  await page.getByLabel('Password').fill('wrong')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('alert')).toHaveText('Invalid username or password.')

  await expect(page.getByLabel('Password')).toBeFocused()
  await page.keyboard.type('retyped')
  await expect(page.getByLabel('Password')).toHaveValue('retyped')
})

test('returns keyboard focus to the code field after a wrong 2FA code', async ({ page, api }) => {
  api.mock('GET', '/api/auth/me', { status: 401 })
  api.mock('POST', '/api/auth/login', { body: { mfaRequired: true } })
  await page.goto('/')
  await page.getByLabel('Username').fill('admin')
  await page.getByLabel('Password').fill('correct horse')
  await page.getByRole('button', { name: 'Sign in' }).click()

  api.mock('POST', '/api/auth/2fa/verify', { status: 401, body: { code: 'INVALID_CODE' } })
  await page.getByLabel('Authentication code').fill('000000')
  await page.getByRole('button', { name: 'Verify' }).click()
  await expect(page.getByRole('alert')).toContainText('not valid')

  await expect(page.getByLabel('Authentication code')).toBeFocused()
  await page.keyboard.type('123456')
  await expect(page.getByLabel('Authentication code')).toHaveValue('123456')
})

test('shows the login page when the session expires while the app is open', async ({ page, api }) => {
  api.mock('GET', '/api/auth/me', { body: admin })
  api.mock('GET', '/api/hosts/overview', { body: [] })
  await page.goto('/')
  await expect(page.getByRole('link', { name: 'Shipir' })).toBeVisible()

  // The server session is gone: the next data request answers 401.
  api.mock('GET', '/api/settings/security', { status: 401 })
  api.mock('GET', '/api/users', { status: 401 })
  await page.getByRole('link', { name: 'Users' }).click()

  await expect(page.getByLabel('Username')).toBeVisible()
})
