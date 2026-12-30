import { ApiError } from '../../shared/api/client.ts'
import i18n from 'i18next'

/** Recognisable parts of the policy's detail lines that get a reason and next step of their own. */
const FILE_SOURCE_REFUSALS: [RegExp, () => string][] = [
  [/ secret \S+ from a file needs the ADMIN role/, () => i18n.t('deployments:deploymentErrors.secretFromFileDenied')],
  [/ config \S+ from a file needs the ADMIN role/, () => i18n.t('deployments:deploymentErrors.configFromFileDenied')],
]
const ADMIN_REFUSALS: [RegExp, () => string][] = [
  ...FILE_SOURCE_REFUSALS,
  [/the existing volume \S+ reaches files of the server/, () => i18n.t('deployments:deploymentErrors.existingVolumeDenied')],
  [/an image of the managed proxy/, () => i18n.t('deployments:deploymentErrors.proxyImageBuildDenied')],
  [/cannot be checked against the managed proxy/, () => i18n.t('deployments:deploymentErrors.proxyImageUncheckedDenied')],
]

function explanations(refusals: [RegExp, () => string][], details: string[]): string[] {
  return refusals.filter(([marker]) => details.some((line) => marker.test(line))).map(([, text]) => text())
}

/** Maps deployment API failures to short user-facing messages. */
export function describeDeploymentError(error: unknown, fallback: string): string {
  if (error instanceof ApiError) {
    switch (error.code) {
      case 'DEPLOYMENT_IN_PROGRESS':
        return i18n.t('deployments:deploymentErrors.aRunIsAlreadyIn')
      case 'FILES_CHANGED_SINCE_REVIEW':
        return i18n.t('deployments:deploymentErrors.filesChangedSinceReview')
      case 'REVIEW_REQUIRED':
        return i18n.t('deployments:deploymentErrors.reviewRequired')
      case 'DEPLOYMENT_NAME_TAKEN':
        return i18n.t('deployments:deploymentErrors.aDeploymentWithThisName')
      case 'RESERVED_NAME':
        return i18n.t('deployments:deploymentErrors.reservedName')
      case 'PROJECT_NAME_IN_USE':
        return i18n.t('deployments:deploymentErrors.projectNameInUse')
      case 'PROJECT_NAME_IN_USE_BY_DRAFT':
        return i18n.t('deployments:deploymentErrors.projectNameInUseByDraft')
      case 'DEPLOYMENT_DIR_NOT_EMPTY':
        return i18n.t('deployments:deploymentErrors.deploymentDirNotEmpty')
      case 'DEPLOYMENT_FILES_NOT_REMOVED':
        return i18n.t('deployments:deploymentErrors.deploymentFilesNotRemoved')
      case 'ENCRYPTION_KEY_MISSING':
        return i18n.t('deployments:deploymentErrors.theServerHasNoEncryption')
      case 'INVALID_DEPLOYMENT_NAME':
        return i18n.t('deployments:deploymentErrors.useLowercaseLettersDigitsHyphens')
      case 'INVALID_COMPOSE':
        return [i18n.t('deployments:deploymentErrors.theComposeFileIsNot'), ...(error.details ?? [])].join(' ')
      case 'ENV_VALUES_RESTRICTED':
        return i18n.t('deployments:deploymentErrors.variableValuesNeedOperateAccess')
      case 'INVALID_ENV':
        return i18n.t('deployments:deploymentErrors.anEnvironmentVariableIsInvalid')
      case 'GIT_MANAGED':
        return i18n.t('deployments:deploymentErrors.theComposeFileOfA')
      case 'GIT_AUTH_FAILED':
        return i18n.t('deployments:deploymentErrors.theRepositoryRejectedTheCredentials')
      case 'GIT_REF_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.theBranchOrTagWas')
      case 'GIT_REPO_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.theRepositoryWasNotFound')
      case 'GIT_UNREACHABLE':
        return i18n.t('deployments:deploymentErrors.theGitServerCouldNot')
      case 'COMPOSE_FILE_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.theRepositoryHasNoCompose')
      case 'INVALID_COMPOSE_PATH':
        return i18n.t('deployments:deploymentErrors.theComposeFilePathMust')
      case 'INVALID_REPO_URL':
        return i18n.t('deployments:deploymentErrors.enterAValidHttpsRepository')
      case 'CREDENTIAL_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.thisCredentialNoLongerExists')
      case 'NOT_A_GIT_DEPLOYMENT':
        return i18n.t('deployments:deploymentErrors.thisDeploymentIsNotSourced')
      case 'NOT_A_FILE_DEPLOYMENT':
        return i18n.t('deployments:deploymentErrors.automaticImageUpdatesAreOnly')
      case 'NOT_DEPLOYED':
        return i18n.t('deployments:deploymentErrors.deployThisDeploymentOnceBefore')
      case 'DEPLOYMENT_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.thisDeploymentNoLongerExists')
      case 'VERSION_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.thisVersionNoLongerExists')
      case 'COMPOSE_DOWN_FAILED':
        return i18n.t('deployments:deploymentErrors.dockerCouldNotStopThe')
      case 'MANAGED_DEPLOYMENT':
        return i18n.t('deployments:deploymentErrors.thisDeploymentIsManagedBy')
      case 'PROJECT_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.thisProjectNoLongerExists')
      case 'PATH_NOT_ALLOWED':
        return i18n.t('deployments:deploymentErrors.theComposeFileOfThis')
      case 'RELATIVE_PATHS_NOT_SUPPORTED':
        return [
          i18n.t('deployments:deploymentErrors.thisProjectUsesPathsRelative'),
          ...(error.details ?? []),
        ].join(' ')
      case 'REMOTE_BIND_MOUNT_DENIED':
        // the file is fine here, old containers are not: advising a named volume would mislead
        if (error.details?.some((line) => line.includes('still mounts files of the server'))) {
          return [i18n.t('deployments:deploymentErrors.serverMountStillAttached'), ...error.details].join(' ')
        }
        return [
          i18n.t('deployments:deploymentErrors.remoteBindMountDenied'),
          ...explanations(FILE_SOURCE_REFUSALS, error.details ?? []),
          ...(error.details ?? []),
        ].join(' ')
      case 'ADMIN_REQUIRED': {
        const reasons = explanations(ADMIN_REFUSALS, error.details ?? [])
        if (reasons.length === 0) return i18n.t('deployments:deploymentErrors.youAreNotAllowedTo')
        return [...reasons, ...(error.details ?? [])].join(' ')
      }
      case 'FILE_TOO_LARGE':
        return i18n.t('deployments:deploymentErrors.theDeploymentFileIsTooLarge')
      case 'HOST_NOT_FOUND':
        return i18n.t('deployments:deploymentErrors.thisEnvironmentNoLongerExists')
      case 'GIT_CLONE_TIMEOUT':
        return i18n.t('deployments:deploymentErrors.readingTheRepositoryTookTooLong')
      case 'GIT_REPO_TOO_LARGE':
        return i18n.t('deployments:deploymentErrors.theRepositoryIsTooLarge')
      case 'INVALID_GIT_REF':
        return i18n.t('deployments:deploymentErrors.theBranchTagOrCommitIsInvalid')
      case 'CREDENTIAL_HOST_MISMATCH':
        return i18n.t('deployments:deploymentErrors.credentialForAnotherHost')
      case 'COMPOSE_FILE_TOO_LARGE':
        return i18n.t('deployments:deploymentErrors.theComposeFileIsTooLarge')
      case 'COMPOSE_UNAVAILABLE':
        return i18n.t('deployments:deploymentErrors.composeCheckCouldNotRun')
      case 'DEPLOYMENT_DIR_TOO_LARGE':
        return i18n.t('deployments:deploymentErrors.theDeploymentDirectoryIsTooLarge')
      case 'DECRYPTION_FAILED':
        return i18n.t('deployments:deploymentErrors.aStoredSecretCouldNotBe')
      case 'GIT_PREVIOUS_FILES_UNKNOWN':
        return i18n.t('deployments:deploymentErrors.theLastVersionFilesAreUnknown')
      default:
        if (error.status === 403) return i18n.t('deployments:deploymentErrors.youAreNotAllowedTo')
    }
  }
  return fallback
}

/**
 * Codes the Git poller can store in `lastPollError`: the remote check and the pull of an automatic redeploy
 * (GitPollingScheduler, DeploymentAutoUpdates). Other codes show the general text.
 */
const POLL_ERRORS: Record<string, string> = {
  get GIT_AUTH_FAILED() { return i18n.t('deployments:deploymentErrors.authenticationFailed') },
  get GIT_REF_NOT_FOUND() { return i18n.t('deployments:deploymentErrors.branchOrTagNotFound') },
  get GIT_REPO_NOT_FOUND() { return i18n.t('deployments:deploymentErrors.repositoryNotFound') },
  get GIT_UNREACHABLE() { return i18n.t('deployments:deploymentErrors.gitServerUnreachable') },
  get COMPOSE_FILE_NOT_FOUND() { return i18n.t('deployments:deploymentErrors.composeFileNotFound') },
  get GIT_CLONE_TIMEOUT() { return i18n.t('deployments:deploymentErrors.readingTheRepositoryTookTooLong') },
  get GIT_REPO_TOO_LARGE() { return i18n.t('deployments:deploymentErrors.theRepositoryIsTooLarge') },
  get GIT_PREVIOUS_FILES_UNKNOWN() { return i18n.t('deployments:deploymentErrors.theLastVersionFilesAreUnknown') },
  get INVALID_GIT_REF() { return i18n.t('deployments:deploymentErrors.theBranchTagOrCommitIsInvalid') },
  get INVALID_REPO_URL() { return i18n.t('deployments:deploymentErrors.enterAValidHttpsRepository') },
  get INVALID_COMPOSE_PATH() { return i18n.t('deployments:deploymentErrors.theComposeFilePathMust') },
  get COMPOSE_FILE_TOO_LARGE() { return i18n.t('deployments:deploymentErrors.theComposeFileIsTooLarge') },
  get CREDENTIAL_NOT_FOUND() { return i18n.t('deployments:deploymentErrors.thisCredentialNoLongerExists') },
  get CREDENTIAL_HOST_MISMATCH() { return i18n.t('deployments:deploymentErrors.credentialForAnotherHostOfDeployment') },
  get ENCRYPTION_KEY_MISSING() { return i18n.t('deployments:deploymentErrors.theServerHasNoEncryptionKeyForSecrets') },
  get DECRYPTION_FAILED() { return i18n.t('deployments:deploymentErrors.aStoredSecretCouldNotBe') },
  get COMPOSE_UNAVAILABLE() { return i18n.t('deployments:deploymentErrors.composeCheckCouldNotRun') },
  get INVALID_COMPOSE() { return i18n.t('deployments:deploymentErrors.theComposeFileInRepoIsNotValid') },
  get INVALID_ENV() { return i18n.t('deployments:deploymentErrors.anEnvironmentVariableIsInvalid') },
  get ADMIN_REQUIRED() { return i18n.t('deployments:deploymentErrors.theComposeNeedsAdminRights') },
  get PROJECT_NAME_IN_USE_BY_DRAFT() { return i18n.t('deployments:deploymentErrors.projectNameInUseByDraft') },
  get REMOTE_BIND_MOUNT_DENIED() { return i18n.t('deployments:deploymentErrors.theComposeMountsServerFolders') },
}

/** Short text for the `lastPollError` code of a Git deployment's auto-update check. */
export function describePollError(code: string): string {
  return POLL_ERRORS[code] ?? i18n.t('deployments:deploymentErrors.theLastCheckFailed')
}
