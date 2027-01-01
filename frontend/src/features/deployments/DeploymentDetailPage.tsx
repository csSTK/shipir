import { useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { ApiError } from '../../shared/api/client.ts'
import { SeverityBadge, useVulnerabilitySummary } from '../vulnerabilities/index.ts'
import { Badge, blockingError, Button, Card, ConfirmDialog, PageHeader, Skeleton, StaleNotice } from '../../shared/ui/index.ts'
import { useCurrentUser } from '../auth/index.ts'
import {
  useDeleteDeployment,
  useDeployDeployment,
  useGitPull,
  useGitRedeploy,
  useManagedDeployment,
  usePullUpdate,
  useRollbackDeployment,
  useDeploymentVersions,
  useStopDeployment,
  type ManagedDeploymentStatus,
  type DeploymentVersion,
} from './api.ts'
import { VersionDiff } from './diff/index.ts'
import { DeploymentRunPanel, type StartedRun } from './DeploymentRunPanel.tsx'
import { GitSourcePanel } from './GitSourcePanel.tsx'
import { ImageAutoUpdatePanel } from './ImageAutoUpdatePanel.tsx'
import { DeploymentLogsPanel } from './logs/DeploymentLogsPanel.tsx'
import { ConfigFilesPanel } from './config-files/index.ts'
import { ServicesCard } from './services/index.ts'
import { UptimeCard } from './uptime/index.ts'
import { WebhookCard } from './webhook/index.ts'
import { DeployFilesReview } from './DeployFilesReview.tsx'
import { DeploymentContentPanel } from './DeploymentContentPanel.tsx'
import { describeDeploymentError } from './deploymentErrors.ts'
import { useTranslation } from 'react-i18next'
import { Trans } from '../../shared/i18n/Trans.tsx'
import i18n from 'i18next'
import { formatDateTime } from '../../shared/i18n/format.ts'
import './DeploymentDetailPage.css'

const STATUS: Record<ManagedDeploymentStatus, { label: string; tone: 'ok' | 'bad' | 'muted' }> = {
  RUNNING: { get label() { return i18n.t('deployments:DeploymentDetailPage.running') }, tone: 'ok' },
  STOPPED: { get label() { return i18n.t('deployments:DeploymentDetailPage.stopped') }, tone: 'muted' },
  ERROR: { get label() { return i18n.t('deployments:DeploymentDetailPage.error') }, tone: 'bad' },
}

const SOURCE_LABEL = { get MANUAL() { return i18n.t('deployments:DeploymentDetailPage.manual') }, get GIT() { return i18n.t('deployments:DeploymentDetailPage.git') }, get ROLLBACK() { return i18n.t('deployments:DeploymentDetailPage.rollback') } } as const

function formatDate(iso: string | null): string {
  return iso ? formatDateTime(iso) : i18n.t('deployments:DeploymentDetailPage.never')
}

type Dialog = { kind: 'delete' } | { kind: 'stop' } | { kind: 'deploy'; draftId: string | null; noHistory: boolean } | { kind: 'redeploy' } | { kind: 'update' } | { kind: 'rollback'; version: DeploymentVersion } | null

/** `/environments/:id/deployments/:deploymentId`: status, actions, content and version history of a managed deployment. */
export function DeploymentDetailPage() {
  const { id: hostId = '', deploymentId = '' } = useParams()
  // The route keeps this element when only the ids change. The key drops all local state (open editor with its
  // YAML and variables, run output, dialogs), so nothing of one deployment can be saved to or shown for another.
  return <DeploymentDetail key={`${hostId}/${deploymentId}`} hostId={hostId} deploymentId={deploymentId} />
}

function DeploymentDetail({ hostId, deploymentId }: { hostId: string; deploymentId: string }) {
  const { t } = useTranslation('deployments')
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const { data: user } = useCurrentUser()
  const deployment = useManagedDeployment(hostId, deploymentId)
  // The role only says what the account may ever do; the grant on this host/deployment decides (VIEW-only grants
  // get 403s on every write, e.g. ENV_VALUES_RESTRICTED), so the server's `canOperate` flag gates the controls too.
  const roleMayWrite = user?.role === 'ADMIN' || user?.role === 'OPERATOR'
  const viewOnlyGrant = roleMayWrite && deployment.data?.canOperate === false
  const canWrite = roleMayWrite && !viewOnlyGrant
  const versions = useDeploymentVersions(hostId, deploymentId)
  const vulnerabilities = useVulnerabilitySummary(hostId)
  const deploy = useDeployDeployment(hostId)
  const redeploy = useGitRedeploy(hostId)
  const gitPull = useGitPull(hostId)
  const pullUpdate = usePullUpdate(hostId)
  const stop = useStopDeployment(hostId)
  const rollback = useRollbackDeployment(hostId)
  const remove = useDeleteDeployment(hostId)

  const [dialog, setDialog] = useState<Dialog>(null)
  /** The content panel is in edit mode: Deploy would use the saved draft, not the edits. */
  const [contentEditing, setContentEditing] = useState(false)
  const [started, setStarted] = useState<StartedRun | null>(null)
  const [actionError, setActionError] = useState<string | null>(null)
  const [dialogError, setDialogError] = useState<string | null>(null)

  const listPath = `/environments/${hostId}/deployments`
  const closeDialog = () => {
    setDialog(null)
    setDialogError(null)
  }

  if (deployment.isPending) {
    return (
      <section className="ui-page sd" aria-busy="true">
        <div role="status" aria-label={t('DeploymentDetailPage.loadingDeployment')} className="sd-skeleton">
          <Skeleton height="2rem" width="40%" />
          <Skeleton height="10rem" />
        </div>
      </section>
    )
  }

  // A failed refetch keeps the page (and every draft on it) unless access is revoked or the deployment is gone.
  const loadError = blockingError(deployment)

  if (loadError instanceof ApiError && loadError.status === 403) {
    // Only the managed proxy deployment answers 403 on its detail (ADMIN only): it is operated through Domains.
    return (
      <section className="ui-page sd">
        <Link className="sd-back" to={listPath}>
          {t('DeploymentDetailPage.deployments')}
        </Link>
        <PageHeader title={t('DeploymentDetailPage.managedViaDomains')} />
        <p role="status" className="sd-muted">
          {t('DeploymentDetailPage.managedViaDomainsHint')}
        </p>
        <div>
          <Link to={`/environments/${hostId}/domains`}>{t('DeploymentDetailPage.openDomains')}</Link>
        </div>
      </section>
    )
  }

  if (loadError || deployment.data === undefined) {
    const notFound = loadError instanceof ApiError && loadError.code === 'DEPLOYMENT_NOT_FOUND'
    return (
      <section className="ui-page sd">
        <Link className="sd-back" to={listPath}>
          {t('DeploymentDetailPage.deployments')}
        </Link>
        <PageHeader title={notFound ? t('DeploymentDetailPage.deploymentNotFound') : t('DeploymentDetailPage.couldNotLoadTheDeployment')} />
        <p role="alert" className="sd-muted">
          {notFound ? t('DeploymentDetailPage.thisDeploymentDoesNotExist') : describeDeploymentError(loadError, t('DeploymentDetailPage.somethingWentWrongTryAgain'))}
        </p>
        {!notFound && (
          <div>
            <Button variant="secondary" onClick={() => void deployment.refetch()}>
              {t('DeploymentDetailPage.retry')}
            </Button>
          </div>
        )}
      </section>
    )
  }

  const data = deployment.data
  // Undefined while unknown (still loading, or the request failed without earlier data): not the same as never deployed.
  const knownVersions = blockingError(versions) ? undefined : versions.data
  const hasDeployed = knownVersions?.some((v) => v.deployed) ?? false
  // After a failed refresh the cached list may be outdated, so it cannot prove that nothing was deployed.
  const neverDeployed = !versions.error && knownVersions !== undefined && !hasDeployed
  const busy = deploy.isPending || redeploy.isPending || gitPull.isPending || pullUpdate.isPending || stop.isPending || rollback.isPending

  function startDeploy() {
    setActionError(null)
    deploy.mutate(deploymentId, {
      onSuccess: (d) => setStarted({ kind: 'deploy', runId: d.runId }),
      onError: (err) => setActionError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotStartTheDeployment'))),
    })
  }

  function onDeployClick() {
    // A draft that will be snapshotted and a deployed version to compare with: confirm with the diff first.
    const draft = knownVersions?.find((v) => !v.deployed)
    const withDiff = draft !== undefined && hasDeployed
    // Without a current history there may be changes nobody can see: ask instead of starting at once.
    const noHistory = knownVersions === undefined || (versions.error !== null && !withDiff)
    // An ADMIN's deploy approves every file in the directory for later automatic runs: show them first.
    if (withDiff || noHistory || user?.role === 'ADMIN') setDialog({ kind: 'deploy', draftId: withDiff ? draft.id : null, noHistory })
    else startDeploy()
  }

  function confirmDeploy() {
    closeDialog()
    startDeploy()
  }

  function startRedeploy() {
    setActionError(null)
    redeploy.mutate({ deploymentId }, {
      onSuccess: (d) => setStarted({ kind: 'redeploy', runId: d.runId }),
      onError: (err) => setActionError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotStartTheRedeployment'))),
    })
  }

  // An ADMIN's run stores a hash that approves every file in the directory for later automatic runs: show them first.
  // Two steps for an ADMIN: pull into the checkout, review the pulled files, then confirm with the reviewed hash.
  function startReview() {
    setDialogError(null)
    gitPull.mutate(deploymentId, {
      onError: (err) => setDialogError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotPullTheRepository'))),
    })
  }

  function confirmRedeploy() {
    if (!gitPull.data) {
      startReview()
      return
    }
    redeploy.mutate({ deploymentId, review: gitPull.data }, {
      onSuccess: (d) => { closeDialog(); setStarted({ kind: 'redeploy', runId: d.runId }) },
      onError: (err) => {
        setDialogError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotStartTheRedeployment')))
        // the files changed after the review: show the current ones
        if (err instanceof ApiError && err.code === 'FILES_CHANGED_SINCE_REVIEW') {
          gitPull.mutate(deploymentId, { onError: () => undefined })
        }
      },
    })
  }

  function onRedeployClick() {
    if (user?.role === 'ADMIN') {
      setDialog({ kind: 'redeploy' })
      startReview()
    } else startRedeploy()
  }

  function onPullUpdateClick() {
    if (user?.role === 'ADMIN') setDialog({ kind: 'update' })
    else startPullUpdate()
  }

  function startPullUpdate() {
    setActionError(null)
    pullUpdate.mutate(deploymentId, {
      onSuccess: (d) => setStarted({ kind: 'update', runId: d.runId }),
      onError: (err) => setActionError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotStartTheUpdate'))),
    })
  }

  function confirmStop() {
    setDialogError(null)
    stop.mutate(deploymentId, {
      onSuccess: closeDialog,
      onError: (err) => setDialogError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotStopTheDeployment'))),
    })
  }

  function confirmRollback(version: DeploymentVersion) {
    setDialogError(null)
    rollback.mutate(
      { deploymentId, versionId: version.id },
      {
        onSuccess: (d) => {
          setStarted({ kind: 'rollback', runId: d.runId })
          closeDialog()
        },
        onError: (err) => setDialogError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotStartTheRollback'))),
      },
    )
  }

  function confirmDelete() {
    setDialogError(null)
    remove.mutate(deploymentId, {
      onSuccess: () => navigate(listPath),
      onError: (err) => setDialogError(describeDeploymentError(err, t('DeploymentDetailPage.couldNotDeleteTheDeployment'))),
    })
  }

  const status = STATUS[data.status]

  return (
    <section className="ui-page sd">
      <Link className="sd-back" to={listPath}>
        {t('DeploymentDetailPage.deployments')}
      </Link>
      <PageHeader
        title={data.name}
        subtitle={
          <span className="sd-meta">
            <Badge tone={status.tone}>{status.label}</Badge>
            <SeverityBadge hostId={hostId} entry={vulnerabilities?.deployments.find((d) => d.deploymentId === deploymentId)} subject={data.name} target={{ kind: 'deployment', id: deploymentId }} />
            <span>{data.source === 'GIT' ? t('DeploymentDetailPage.fromGit') : t('DeploymentDetailPage.composeFile')}</span>
            <span>{t('DeploymentDetailPage.lastDeployedDate', { date: formatDate(data.lastDeployedAt) })}</span>
          </span>
        }
        actions={
          canWrite ? (
            <div className="sd-actions sd-actions--header">
              <Button variant="primary" onClick={onDeployClick}
                disabled={busy || versions.isPending || contentEditing}
                title={contentEditing ? t('DeploymentDetailPage.saveOrCancelEditsFirst') : undefined}
              >
                {t('DeploymentDetailPage.deploy')}
              </Button>
              {data.source === 'GIT' && (
                <Button
                  variant="secondary"
                  onClick={onRedeployClick}
                  disabled={busy || contentEditing}
                  title={contentEditing ? t('DeploymentDetailPage.saveOrCancelEditsFirst') : undefined}
                >
                  {t('DeploymentDetailPage.pullRedeploy')}
                </Button>
              )}
              {data.source === 'FILE' && (
                <Button
                  variant="secondary"
                  onClick={onPullUpdateClick}
                  disabled={busy || versions.isPending || neverDeployed || contentEditing}
                  title={
                    contentEditing ? t('DeploymentDetailPage.saveOrCancelEditsFirst')
                      : versions.isPending ? t('DeploymentDetailPage.loadingVersions')
                        : neverDeployed ? t('DeploymentDetailPage.deployOnceFirst')
                          : t('DeploymentDetailPage.pullNewerImagesAndRecreate')
                  }
                >
                  {pullUpdate.isPending ? t('DeploymentDetailPage.updating') : t('DeploymentDetailPage.pullUpdate')}
                </Button>
              )}
              <Button variant="secondary" onClick={() => setDialog({ kind: 'stop' })} disabled={busy}>
                {t('DeploymentDetailPage.stop')}
              </Button>
              <Button variant="danger" onClick={() => setDialog({ kind: 'delete' })} disabled={busy}>
                {t('DeploymentDetailPage.delete')}
              </Button>
            </div>
          ) : undefined
        }
      />

      {viewOnlyGrant && (
        <p role="note" className="sd-muted">
          {t('DeploymentDetailPage.viewOnlyGrantHint')}
        </p>
      )}
      {data.systemManaged && (
        <p role="note" className="sd-muted">
          {t('DeploymentDetailPage.managedViaDomainsHint')} <Link to={`/environments/${hostId}/domains`}>{t('DeploymentDetailPage.openDomains')}</Link>
        </p>
      )}
      {actionError && (
        <p role="alert" className="ui-error">
          {actionError}
        </p>
      )}
      {started && (
        <DeploymentRunPanel
          key={started.runId}
          run={started}
          onFinished={() => void queryClient.invalidateQueries({ queryKey: ['hosts', hostId] })}
        />
      )}

      {/* Not keyed on the saved values (the panels resync with refetched ones themselves): that would remount a panel when the save refetches the detail and drop its 'Saved' message. */}
      {data.git && <GitSourcePanel deploymentId={deploymentId} hostId={hostId} git={data.git} canWrite={canWrite} />}

      {data.imageAutoUpdate && (
        <ImageAutoUpdatePanel
          deploymentId={deploymentId}
          hostId={hostId}
          info={data.imageAutoUpdate}
          canWrite={canWrite}
        />
      )}

      <DeploymentContentPanel deployment={data} hostId={hostId} canWrite={canWrite} onEditingChange={setContentEditing} />

      <ServicesCard
        hostId={hostId}
        deploymentId={deploymentId}
        activeProfiles={data.profiles ?? []}
        canOperate={canWrite}
        onRunStarted={(kind, runId) => {
          setActionError(null)
          setStarted({ kind, runId })
        }}
      />

      <DeploymentLogsPanel hostId={hostId} project={data.name} />

      <ConfigFilesPanel hostId={hostId} deploymentId={deploymentId} canWrite={canWrite} />

      <WebhookCard hostId={hostId} deploymentId={deploymentId} canOperate={canWrite} />
      <UptimeCard hostId={hostId} deploymentId={deploymentId} canOperate={canWrite} />

      <Card className="sd-panel">
        <h3 className="sd-panel__title">{t('DeploymentDetailPage.versions')}</h3>
        {versions.isPending ? (
          <p className="sd-muted">{t('DeploymentDetailPage.loadingVersions')}</p>
        ) : versions.error ? (
          <p role="alert" className="ui-error">
            {describeDeploymentError(versions.error, t('DeploymentDetailPage.couldNotLoadTheVersions'))}
          </p>
        ) : versions.data.length === 0 ? (
          <p className="sd-muted">{t('DeploymentDetailPage.noVersionsYetDeployThe')}</p>
        ) : (
          <ul className="sd-versions" aria-label={t('DeploymentDetailPage.versions')}>
            {versions.data.map((v) => (
              <li key={v.id} className="sd-version">
                <div className="sd-version__main">
                  <span className="sd-version__source">
                    {SOURCE_LABEL[v.source]}
                    {v.commitSha ? ` · ${v.commitSha.slice(0, 7)}` : ''}
                  </span>
                  <span className="sd-muted">
                    {formatDate(v.createdAt)}
                    {v.createdBy ? ` · ${v.createdBy}` : ''}
                  </span>
                </div>
                <div className="sd-version__tags">
                  {v.current && <Badge tone="ok">{t('DeploymentDetailPage.current')}</Badge>}
                  {!v.deployed && <Badge tone="muted">{t('DeploymentDetailPage.draft')}</Badge>}
                </div>
                {canWrite && v.deployed && !v.current && (
                  <Button variant="secondary" aria-label={t('DeploymentDetailPage.rollBackToDate', { date: formatDate(v.createdAt) })} onClick={() => setDialog({ kind: 'rollback', version: v })} disabled={busy}>
                    {t('DeploymentDetailPage.rollback')}
                  </Button>
                )}
              </li>
            ))}
          </ul>
        )}
      </Card>

      {dialog?.kind === 'stop' && (
        <ConfirmDialog title={t('DeploymentDetailPage.stopDeployment')} confirmLabel={t('DeploymentDetailPage.stop')} loading={stop.isPending} error={dialogError} onConfirm={confirmStop} open onOpenChange={(open) => !open && closeDialog()}>
          <Trans t={t} i18nKey="DeploymentDetailPage.stopNameItsContainersAre" values={{ name: data.name }} components={{ strong: <strong /> }} />
        </ConfirmDialog>
      )}
      {dialog?.kind === 'deploy' && (
        <ConfirmDialog
          size="xl"
          title={dialog.draftId ? t('DeploymentDetailPage.deployChanges') : t('DeploymentDetailPage.reviewBeforeDeploying')}
          confirmLabel={t('DeploymentDetailPage.deploy')}
          error={dialogError}
          onConfirm={confirmDeploy}
          open onOpenChange={(open) => !open && closeDialog()}
          details={
            <>
              {dialog.draftId && <VersionDiff hostId={hostId} deploymentId={deploymentId} versionId={dialog.draftId} />}
              {user?.role === 'ADMIN' && <DeployFilesReview hostId={hostId} deploymentId={deploymentId} />}
            </>
          }
        >
          {dialog.noHistory ? (
            <Trans t={t} i18nKey="DeploymentDetailPage.deployNameWithoutHistory" values={{ name: data.name }} components={{ strong: <strong /> }} />
          ) : dialog.draftId ? (
            <Trans t={t} i18nKey="DeploymentDetailPage.deployNameWithTheseChanges" values={{ name: data.name }} components={{ strong: <strong /> }} />
          ) : (
            <Trans t={t} i18nKey="DeploymentDetailPage.deployNameThisApprovesTheFiles" values={{ name: data.name }} components={{ strong: <strong /> }} />
          )}
        </ConfirmDialog>
      )}
      {dialog?.kind === 'redeploy' && (
        <ConfirmDialog
          size="xl"
          title={t('DeploymentDetailPage.reviewBeforeRedeploying')}
          confirmLabel={gitPull.isError ? t('DeploymentDetailPage.pullAgain') : t('DeploymentDetailPage.pullRedeploy')}
          onConfirm={confirmRedeploy}
          loading={gitPull.isPending || redeploy.isPending}
          error={dialogError}
          open onOpenChange={(open) => !open && closeDialog()}
          details={
            gitPull.isPending ? (
              <p role="status" className="dfr-note">{t('DeploymentDetailPage.pullingTheRepository')}</p>
            ) : gitPull.data ? (
              <DeployFilesReview hostId={hostId} deploymentId={deploymentId} commitSha={gitPull.data.commitSha} graphHash={gitPull.data.graphHash} />
            ) : null
          }
        >
          <Trans t={t} i18nKey="DeploymentDetailPage.redeployNameApprovesTheFiles" values={{ name: data.name }} components={{ strong: <strong /> }} />
        </ConfirmDialog>
      )}
      {dialog?.kind === 'update' && (
        <ConfirmDialog
          size="xl"
          title={t('DeploymentDetailPage.reviewBeforeUpdating')}
          confirmLabel={t('DeploymentDetailPage.pullUpdate')}
          onConfirm={() => { closeDialog(); startPullUpdate() }}
          open onOpenChange={(open) => !open && closeDialog()}
          details={<DeployFilesReview hostId={hostId} deploymentId={deploymentId} />}
        >
          <Trans t={t} i18nKey="DeploymentDetailPage.updateNameApprovesTheFiles" values={{ name: data.name }} components={{ strong: <strong /> }} />
        </ConfirmDialog>
      )}
      {dialog?.kind === 'delete' && (
        <ConfirmDialog title={t('DeploymentDetailPage.deleteDeployment')} confirmLabel={t('DeploymentDetailPage.delete')} danger loading={remove.isPending} error={dialogError} onConfirm={confirmDelete} open onOpenChange={(open) => !open && closeDialog()}>
          <Trans t={t} i18nKey="DeploymentDetailPage.deleteNameItsContainersAre" values={{ name: data.name }} components={{ strong: <strong /> }} />
        </ConfirmDialog>
      )}
      {dialog?.kind === 'rollback' && (
        <ConfirmDialog
          size="xl"
          title={t('DeploymentDetailPage.rollBackDeployment')}
          confirmLabel={t('DeploymentDetailPage.rollBack')}
          loading={rollback.isPending}
          error={dialogError}
          onConfirm={() => confirmRollback(dialog.version)}
          open onOpenChange={(open) => !open && closeDialog()}
          details={
            <>
              <VersionDiff hostId={hostId} deploymentId={deploymentId} versionId={dialog.version.id} />
              {user?.role === 'ADMIN' && <DeployFilesReview hostId={hostId} deploymentId={deploymentId} />}
            </>
          }
        >
          <Trans t={t} i18nKey="DeploymentDetailPage.redeployNameWithTheVersion" values={{ name: data.name, date: formatDate(dialog.version.createdAt) }} components={{ strong: <strong /> }} />
        </ConfirmDialog>
      )}
      <StaleNotice query={deployment} sticky />
    </section>
  )
}
