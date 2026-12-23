import { describe, expect, it } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import '../../shared/i18n/index.ts'
import { describeDeploymentError } from './deploymentErrors.ts'

describe('describeDeploymentError', () => {
  it('explains the remote bind mount denial (shipr-kqbc.61) instead of the generic 403 text', () => {
    const error = new ApiError(403, 'x', 'REMOTE_BIND_MOUNT_DENIED')
    const text = describeDeploymentError(error, 'fallback')
    expect(text).toMatch(/bind mount/i)
    expect(text).toMatch(/named volume/i)
  })

  it('says that a stored compose or env file is too large, not the generic error', () => {
    const error = new ApiError(413, 'x', 'FILE_TOO_LARGE')
    expect(describeDeploymentError(error, 'fallback')).toMatch(/too large/i)
  })

  it('lists the other violations of a mixed refusal', () => {
    const error = new ApiError(403, 'x', 'REMOTE_BIND_MOUNT_DENIED', undefined, ['x: privileged'])
    expect(describeDeploymentError(error, 'fallback')).toMatch(/named volume.*x: privileged/i)
  })

  it('tells the user that only an admin may mount server folders, on any environment', () => {
    const text = describeDeploymentError(new ApiError(403, 'x', 'REMOTE_BIND_MOUNT_DENIED'), 'fallback')
    expect(text).toMatch(/named volume/i)
    expect(text).toMatch(/administrator/i)
    expect(text).not.toMatch(/remote/i)
  })

  const refusal = (code: string, ...details: string[]) =>
    describeDeploymentError(new ApiError(403, 'x', code, undefined, details), 'fallback')

  it('says to stop a deployment that still has a server folder mounted, without advising a named volume', () => {
    const text = refusal('REMOTE_BIND_MOUNT_DENIED', 'container web: still mounts files of the server: /srv')
    expect(text).toMatch(/stop it first, then save and deploy again/i)
    expect(text).toContain('/srv')
    expect(text).not.toMatch(/named volume/i)
  })

  it.each([
    ['x: secret k from a file needs the ADMIN role (use environment: or ask an admin): /d/k', /secret from a file.*environment:/i],
    ['x: config k from a file needs the ADMIN role (use content: or environment:, or ask an admin): /d/k', /config from a file.*content:/i],
    ['volume d: the existing volume web_d reaches files of the server through its driver options; only the ADMIN role may use it', /already exists on the server.*another volume name/i],
    ['x: build tags traefik:v3, an image of the managed proxy; choose another name', /reverse proxy.*another name/i],
    ['x: build image a:1 cannot be checked against the managed proxy\'s images; ask an admin', /cannot check.*ask an administrator/i],
  ])('explains the reason and next step of %s', (detail, expected) => {
    const text = refusal('ADMIN_REQUIRED', detail)
    expect(text).toMatch(expected)
    expect(text).toContain(detail)
    expect(text).not.toMatch(/named volume/i)
  })

  it('keeps the general text for other admin-only settings', () => {
    expect(refusal('ADMIN_REQUIRED', 'x: privileged')).toMatch(/not allowed/i)
  })

  it('adds the file secret advice to a refusal that also has bind mounts', () => {
    const text = refusal('REMOTE_BIND_MOUNT_DENIED', 'x: secret k from a file needs the ADMIN role (use environment: or ask an admin): /d/k')
    expect(text).toMatch(/secret from a file/i)
  })
})
