import { describe, expect, it } from 'vitest'
import i18n from 'i18next'
import { ApiError } from '../../shared/api/client.ts'
import '../../shared/i18n/index.ts'
import { describeProxyError } from './domainErrors.ts'

describe('describeProxyError', () => {
  it.each(['PROJECT_NAME_IN_USE', 'PROJECT_NAME_IN_USE_BY_DRAFT'])('asks to remove the containers already running under the fixed proxy name (%s)', (code) => {
    const text = describeProxyError(new ApiError(409, 'x', code))
    expect(text).toMatch(/shipir-proxy/)
    expect(text).toMatch(/remove/i)
    expect(text).not.toBe(i18n.t('domains:errors.generic'))
  })

  it('asks for an admin to remove the folder left under the fixed proxy name', () => {
    const text = describeProxyError(new ApiError(409, 'x', 'DEPLOYMENT_DIR_NOT_EMPTY'))
    expect(text).toMatch(/folder/i)
    expect(text).toMatch(/admin/i)
    expect(text).toMatch(/shipir-proxy/)
    expect(text).not.toBe(i18n.t('domains:errors.generic'))
  })
})
