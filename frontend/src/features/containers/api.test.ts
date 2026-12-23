import { describe, expect, it } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import '../../shared/i18n/index.ts'
import { describeActionError } from './api.ts'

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
