import { describe, expect, it } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { describeCreateError } from './createResource.ts'

describe('describeCreateError', () => {
  it('tells the user to try again when the image changed during create', () => {
    const text = describeCreateError(new ApiError(409, 'x', 'CONTAINER_IMAGE_CHANGED'), 'container', 'INVALID_CONTAINER_SPEC')

    expect(text).toMatch(/image changed.*try again/i)
  })

  it('explains host-level settings when a recreate is refused for a non-admin', () => {
    const text = describeCreateError(
      new ApiError(403, 'x', 'ADMIN_REQUIRED'),
      'container',
      'INVALID_CONTAINER_SPEC',
      'recreate',
    )

    expect(text).toMatch(/host-level settings/i)
    expect(text).toMatch(/administrator/i)
    expect(text).not.toMatch(/only administrators may use these options/i)
  })

  it('keeps the generic administrator text for create and duplicate', () => {
    const error = new ApiError(403, 'x', 'ADMIN_REQUIRED')

    expect(describeCreateError(error, 'container', 'INVALID_CONTAINER_SPEC')).toBe(
      'Only administrators may use these options.',
    )
    expect(describeCreateError(error, 'container', 'INVALID_CONTAINER_SPEC', 'duplicate')).toBe(
      'Only administrators may use these options.',
    )
  })
})
