import { describe, expect, it } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import '../../shared/i18n/index.ts'
import { describeActionError, describeEditError } from './api.ts'

describe('describeEditError', () => {
  it('explains host-level settings when recreate is refused for a non-admin', () => {
    const text = describeEditError(new ApiError(403, 'x', 'ADMIN_REQUIRED'), 'recreate')
    expect(text).toMatch(/host-level settings/i)
    expect(text).toMatch(/administrator/i)
  })
})

describe('describeActionError', () => {
  it('explains that only an administrator may start a container that mounts from the server', () => {
    const text = describeActionError(new ApiError(403, 'x', 'ADMIN_REQUIRED'))
    expect(text).toMatch(/folder or file/i)
    expect(text).toMatch(/administrator/i)
  })

  it('keeps the general text for other refusals', () => {
    expect(describeActionError(new ApiError(403, 'x', 'FORBIDDEN'))).not.toMatch(/folder or file/i)
  })
})
