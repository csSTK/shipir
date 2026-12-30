import { afterEach, describe, expect, it } from 'vitest'
import { ApiError } from '../../shared/api/client.ts'
import i18n from 'i18next'
import '../../shared/i18n/index.ts'
import { describeDeploymentError, describePollError } from './deploymentErrors.ts'

describe('describeDeploymentError', () => {
  it('explains the remote bind mount denial (shipr-kqbc.61) instead of the generic 403 text', () => {
    const error = new ApiError(403, 'x', 'REMOTE_BIND_MOUNT_DENIED')
    const text = describeDeploymentError(error, 'fallback')
    expect(text).toMatch(/bind mount/i)
    expect(text).toMatch(/named volume/i)
  })

  it('points to adopting or another name when a project Shipir does not manage already uses the name', () => {
    const text = describeDeploymentError(new ApiError(409, 'x', 'PROJECT_NAME_IN_USE'), 'fallback')
    expect(text).toMatch(/adopt/i)
    expect(text).toMatch(/another name/i)
  })

  it('tells the owner of a draft over a foreign project to delete it, then adopt or rename', () => {
    const text = describeDeploymentError(new ApiError(409, 'x', 'PROJECT_NAME_IN_USE_BY_DRAFT'), 'fallback')
    expect(text).toMatch(/delete this deployment.*containers stay.*adopt.*another name/i)
    expect(describePollError('PROJECT_NAME_IN_USE_BY_DRAFT')).toBe(text)
  })

  it('explains that the server still has files under the deployment name', () => {
    const error = new ApiError(409, 'x', 'DEPLOYMENT_DIR_NOT_EMPTY')
    expect(describeDeploymentError(error, 'fallback')).toMatch(/still has files/i)
  })

  it('says that a delete kept the deployment because its files could not be removed', () => {
    const error = new ApiError(409, 'x', 'DEPLOYMENT_FILES_NOT_REMOVED')
    expect(describeDeploymentError(error, 'fallback')).toMatch(/was kept.*could not be removed/i)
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

describe('describeDeploymentError for Git and deploy errors without their own text', () => {
  const codes = [
    'GIT_CLONE_TIMEOUT',
    'GIT_REPO_TOO_LARGE',
    'INVALID_GIT_REF',
    'CREDENTIAL_HOST_MISMATCH',
    'COMPOSE_FILE_TOO_LARGE',
    'COMPOSE_UNAVAILABLE',
    'DEPLOYMENT_DIR_TOO_LARGE',
    'DECRYPTION_FAILED',
    'GIT_PREVIOUS_FILES_UNKNOWN',
  ]

  afterEach(async () => {
    await i18n.changeLanguage('en')
  })

  it.each(['en', 'de'] as const)('gives every code its own message in %s', async (language) => {
    await i18n.changeLanguage(language)
    const texts = codes.map((code) => describeDeploymentError(new ApiError(409, 'x', code), 'fallback'))
    texts.forEach((text) => expect(text).not.toBe('fallback'))
    expect(new Set(texts).size).toBe(codes.length)
  })

  it('has German texts that differ from the English ones', async () => {
    const english = codes.map((code) => describeDeploymentError(new ApiError(409, 'x', code), 'fallback'))
    await i18n.changeLanguage('de')
    const german = codes.map((code) => describeDeploymentError(new ApiError(409, 'x', code), 'fallback'))
    german.forEach((text, index) => expect(text).not.toBe(english[index]))
  })

  it('keeps the fallback for an unknown code', () => {
    expect(describeDeploymentError(new ApiError(500, 'x', 'SOMETHING_NEW'), 'fallback')).toBe('fallback')
  })

  it('tells the user to shrink the compose file for COMPOSE_FILE_TOO_LARGE', () => {
    expect(describeDeploymentError(new ApiError(400, 'x', 'COMPOSE_FILE_TOO_LARGE'), 'fallback')).toMatch(/500 KB/)
  })
})

describe('describePollError', () => {
  const codes = [
    'GIT_AUTH_FAILED',
    'GIT_REF_NOT_FOUND',
    'GIT_REPO_NOT_FOUND',
    'GIT_UNREACHABLE',
    'COMPOSE_FILE_NOT_FOUND',
    'GIT_CLONE_TIMEOUT',
    'GIT_REPO_TOO_LARGE',
    'GIT_PREVIOUS_FILES_UNKNOWN',
    'INVALID_GIT_REF',
    'INVALID_REPO_URL',
    'INVALID_COMPOSE_PATH',
    'COMPOSE_FILE_TOO_LARGE',
    'CREDENTIAL_NOT_FOUND',
    'CREDENTIAL_HOST_MISMATCH',
    'ENCRYPTION_KEY_MISSING',
    'DECRYPTION_FAILED',
    'COMPOSE_UNAVAILABLE',
    'INVALID_COMPOSE',
    'INVALID_ENV',
    'ADMIN_REQUIRED',
    'REMOTE_BIND_MOUNT_DENIED',
  ]

  afterEach(async () => {
    await i18n.changeLanguage('en')
  })

  it.each(['en', 'de'] as const)('gives every code the Git poller can store its own text in %s', async (language) => {
    await i18n.changeLanguage(language)
    const texts = codes.map((code) => describePollError(code))
    texts.forEach((text) => expect(text).not.toBe(describePollError('UNEXPECTED')))
    expect(new Set(texts).size).toBe(codes.length)
  })

  it('has German texts that differ from the English ones', async () => {
    const english = codes.map((code) => describePollError(code))
    await i18n.changeLanguage('de')
    codes.map((code) => describePollError(code)).forEach((text, index) => expect(text).not.toBe(english[index]))
  })

  it('keeps the general text for a code the poller cannot store', () => {
    expect(describePollError('UNEXPECTED')).toBe('The last check failed')
  })
})

describe('advice for a credential on another host and an undecryptable secret', () => {
  afterEach(async () => {
    await i18n.changeLanguage('en')
  })

  it('offers a credential for the host when adding, and the administrator fix for an existing deployment', () => {
    const text = describeDeploymentError(new ApiError(400, 'x', 'CREDENTIAL_HOST_MISMATCH'), 'fallback')
    expect(text).toMatch(/when adding a deployment, choose a credential for the repository's host/i)
    expect(text).toMatch(/for an existing deployment, an administrator changes the credential's host/i)
    expect(text).toMatch(/Settings, Git credentials/)
    expect(text).toMatch(/enters the token again/i)
  })

  it('shows the administrator host advice for a poll error, which always concerns an existing deployment', () => {
    const text = describePollError('CREDENTIAL_HOST_MISMATCH')
    expect(text).toMatch(/administrator/i)
    expect(text).toMatch(/Settings, Git credentials/)
    expect(text).not.toMatch(/choose/i)
  })

  it('asks for the encryption key check and re-entry of the secret, without the variables advice', () => {
    const text = describeDeploymentError(new ApiError(502, 'x', 'DECRYPTION_FAILED'), 'fallback')
    expect(text).toMatch(/encryption key/i)
    expect(text).toMatch(/administrator/i)
    expect(text).toMatch(/Git credential.*again|connection secrets.*again/i)
    expect(text).not.toMatch(/variables/i)
  })

  it('gives a poll error the same decryption advice, without the variables advice', () => {
    const text = describePollError('DECRYPTION_FAILED')
    expect(text).toMatch(/encryption key/i)
    expect(text).not.toMatch(/variables/i)
  })

  it('states the German advice with informal du for the host fix', async () => {
    await i18n.changeLanguage('de')
    const text = describeDeploymentError(new ApiError(400, 'x', 'CREDENTIAL_HOST_MISMATCH'), 'fallback')
    expect(text).toMatch(/beim Hinzufügen eines Deployments wähle Zugangsdaten für den Host des Repositorys/i)
    expect(text).toMatch(/für ein bestehendes Deployment ändert ein Administrator den Host der Zugangsdaten unter Einstellungen, Git-Zugangsdaten/i)
  })
})
