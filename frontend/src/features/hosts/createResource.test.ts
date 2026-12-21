import { describe, expect, it } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import { describeCreateError } from './createResource.ts'

describe('describeCreateError', () => {
  it('tells the user to try again when the image changed during create', () => {
    const text = describeCreateError(new ApiError(409, 'x', 'CONTAINER_IMAGE_CHANGED'), 'container', 'INVALID_CONTAINER_SPEC')

    expect(text).toMatch(/image changed.*try again/i)
  })
})
