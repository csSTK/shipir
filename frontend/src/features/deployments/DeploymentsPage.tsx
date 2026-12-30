import { useMemo, useRef, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { FileText, GitBranch, PackagePlus, Play, Square, Trash2 } from 'lucide-react'
import { describeResourceError } from '../hosts/format.ts'
import { useHosts } from '../hosts/api.ts'
import { useCurrentUser } from '../auth/index.ts'
import { SeverityBadge, useVulnerabilitySummary } from '../vulnerabilities/index.ts'
import { Checkbox, Badge, blockingError, Button, ConfirmDialog, PageHeader, ResourceTable, StaleNotice, type MenuEntry, type ResourceColumn, type RowActions } from '../../shared/ui/index.ts'
import {
  useDeployDeployment,
  useManagedDeployments,
  useDeployments,
  useRemoveUnmanagedDeployment,
  useStopDeployment,
  type ManagedDeployment,
  type DeploymentStatus,
} from './api.ts'
import { joinRows, type Row } from './joinRows.ts'
import { AdoptDeploymentDialog } from './AdoptDeploymentDialog.tsx'
import { AddDeploymentDialog } from './AddDeploymentDialog.tsx'
import { describeDeploymentError } from './deploymentErrors.ts'
import { useTranslation } from 'react-i18next'
import { Trans } from '../../shared/i18n/Trans.tsx'
import i18n from 'i18next'
import './DeploymentsPage.css'

const STATUS: Record<DeploymentStatus, { label: string; tone: 'ok' | 'warn' | 'muted' }> = {
  RUNNING: { get label() { return i18n.t('deployments:DeploymentsPage.running') }, tone: 'ok' },
  PARTIAL: { get label() { return i18n.t('deployments:DeploymentsPage.partial') }, tone: 'warn' },
  STOPPED: { get label() { return i18n.t('deployments:DeploymentsPage.stopped') }, tone: 'muted' },
}

const isSystem = (r: Row) => !!(r.managed?.systemManaged || r.live?.systemManaged)

/** `/environments/:id/deployments`: Compose projects of one environment, plus managed deployments. */
export function DeploymentsPage() {
  const { id = '' } = useParams()
  // Keyed by environment: notices and open dialogs never carry over to another one.
  return <EnvironmentDeployments key={id} id={id} />
}

function EnvironmentDeployments({ id }: { id: string }) {
  const { t } = useTranslation('deployments')
  const navigate = useNavigate()
  const { data: user } = useCurrentUser()
  const canWrite = user?.role === 'ADMIN' || user?.role === 'OPERATOR'
  const isAdmin = user?.role === 'ADMIN'
  const live = useDeployments(id)
  const managed = useManagedDeployments(id)
  // Host-level writes (add, template install, adopt, remove) need OPERATE on the host, not just a write role. Fail closed:
  // hidden until the host (and its flag) has loaded.
  const hosts = useHosts()
  const canWriteHost = canWrite && hosts.data?.find((h) => h.id === id)?.canOperate === true
  const summary = useVulnerabilitySummary(id)
  const deploy = useDeployDeployment(id)
  const stop = useStopDeployment(id)
  const remove = useRemoveUnmanagedDeployment(id)
  const [adding, setAdding] = useState(false)
  /** Unmanaged project being adopted. */
  const [adopting, setAdopting] = useState<string | null>(null)
  const [notice, setNotice] = useState<{ tone: 'ok' | 'error'; text: string } | null>(null)
  /** Unmanaged project awaiting confirmation of its removal. */
  const [removing, setRemoving] = useState<string | null>(null)
  const [removeVolumes, setRemoveVolumes] = useState(false)
  const [removeError, setRemoveError] = useState<string | null>(null)
  /** Managed deployment awaiting confirmation of its stop. */
  const [stopping, setStopping] = useState<ManagedDeployment | null>(null)
  const [stopError, setStopError] = useState<string | null>(null)
  // Mirrors `stopping` for request callbacks, which may outlive the dialog they were started from.
  const stoppingRef = useRef<ManagedDeployment | null>(null)

  // A row is only known to be unmanaged once both lists are there.
  const rows = useMemo(
    () => (live.data && managed.data ? joinRows(live.data, managed.data) : undefined),
    [live.data, managed.data],
  )
  const lists = [live, managed]
  const failed = lists.filter((q) => blockingError(q) !== null)
  const loadError = failed[0]?.error
  // Lists that keep their rows although the last refresh failed; a blocking error takes their place.
  const stale = loadError ? [] : lists.filter((q) => q.error !== null)

  function startDeploy(deployment: ManagedDeployment) {
    setNotice(null)
    deploy.mutate(deployment.id, {
      onSuccess: (d) => setNotice({ tone: 'ok', text: t('DeploymentsPage.deploymentOfNameStartedId', { name: deployment.name, runId: d.runId }) }),
      onError: (e) => setNotice({ tone: 'error', text: describeDeploymentError(e, t('DeploymentsPage.couldNotDeployName', { name: deployment.name })) }),
    })
  }

  function openStop(deployment: ManagedDeployment) {
    setNotice(null)
    setStopError(null)
    stoppingRef.current = deployment
    setStopping(deployment)
  }

  function closeStop() {
    stoppingRef.current = null
    setStopping(null)
    setStopError(null)
  }

  function confirmStop() {
    if (!stopping) return
    const { id, name } = stopping
    setStopError(null)
    stop.mutate(id, {
      onSuccess: () => {
        closeStop()
        setNotice({ tone: 'ok', text: t('DeploymentsPage.nameStopped', { name }) })
      },
      onError: (e) => {
        const message = describeDeploymentError(e, t('DeploymentsPage.couldNotStopName', { name }))
        // the error stays in the dialog while it is open; if it was closed meanwhile, it goes to the page notice
        if (stoppingRef.current?.id === id) setStopError(message)
        else setNotice({ tone: 'error', text: message })
      },
    })
  }

  function closeRemove() {
    setRemoving(null)
    setRemoveVolumes(false)
    setRemoveError(null)
  }

  function confirmRemove() {
    if (!removing) return
    const name = removing
    remove.mutate(
      { name, removeVolumes },
      {
        onSuccess: () => {
          closeRemove()
          setNotice({ tone: 'ok', text: t('DeploymentsPage.nameRemoved', { name }) })
        },
        onError: (e) => setRemoveError(describeDeploymentError(e, t('DeploymentsPage.couldNotRemoveName', { name }))),
      },
    )
  }

  const columns: ResourceColumn<Row>[] = [
    {
      id: 'name',
      header: t('DeploymentsPage.name'),
      flex: true,
      sortValue: (r) => r.name,
      render: (r) =>
        r.managed ? (
          <Link className="deployments__link" to={`/environments/${id}/deployments/${r.managed.id}`}>
            {r.name}
          </Link>
        ) : (
          <Link className="deployments__link" to={`/environments/${id}/containers?deployment=${encodeURIComponent(r.name)}`}>
            {r.name}
          </Link>
        ),
    },
    {
      id: 'status',
      header: t('DeploymentsPage.status'),
      sortValue: (r) => r.live?.status ?? r.managed?.status ?? '',
      render: (r) => {
        if (r.live) return <Badge tone={STATUS[r.live.status].tone}>{STATUS[r.live.status].label}</Badge>
        return <Badge tone={r.managed?.status === 'ERROR' ? 'bad' : 'muted'}>{r.managed?.status === 'ERROR' ? t('DeploymentsPage.error') : t('DeploymentsPage.notDeployed')}</Badge>
      },
    },
    {
      id: 'source',
      header: t('DeploymentsPage.source'),
      isEmpty: (r) => !r.managed,
      sortValue: (r) => r.managed?.source ?? '',
      render: (r) =>
        r.managed ? (
          <span className="deployments__source">
            {r.managed.source === 'GIT' ? <GitBranch size={16} strokeWidth={1.75} aria-hidden="true" /> : <FileText size={16} strokeWidth={1.75} aria-hidden="true" />}
            {r.managed.source === 'GIT' ? t('DeploymentsPage.git') : t('DeploymentsPage.file')}
          </span>
        ) : (
          '–'
        ),
    },
    {
      id: 'update',
      header: t('DeploymentsPage.update'),
      isEmpty: (r) => !r.live?.updateAvailable,
      sortValue: (r) => (r.live?.updateAvailable ? 1 : 0),
      render: (r) => {
        if (!r.live?.updateAvailable) return '–'
        const badge = <Badge tone="warn">{t('DeploymentsPage.updateAvailable')}</Badge>
        // Pull & update lives on the detail page of managed deployments.
        return r.managed ? (
          <Link className="deployments__link" to={`/environments/${id}/deployments/${r.managed.id}`} aria-label={t('DeploymentsPage.pullUpdateName', { name: r.name })}>
            {badge}
          </Link>
        ) : (
          badge
        )
      },
    },
    ...(summary
      ? [
          {
            id: 'vulnerabilities',
            header: t('DeploymentsPage.vulnerabilities'),
            isEmpty: (r: Row) => !summary.deployments.some((d) => d.deploymentId === r.managed?.id),
            render: (r: Row) => (
              <SeverityBadge hostId={id} entry={summary.deployments.find((d) => d.deploymentId === r.managed?.id)} subject={r.name} target={r.managed ? { kind: 'deployment', id: r.managed.id } : undefined} />
            ),
          } satisfies ResourceColumn<Row>,
        ]
      : []),
    {
      id: 'running',
      header: t('DeploymentsPage.running'),
      sortValue: (r) => r.live?.runningCount ?? 0,
      render: (r) => (r.live ? `${r.live.runningCount} / ${r.live.containerCount}` : '–'),
    },
    { id: 'dir', header: t('DeploymentsPage.workingDirectory'), flex: true, isEmpty: (r) => !r.live?.workingDir, render: (r) => r.live?.workingDir ?? '–' },
    {
      id: 'managed',
      header: t('DeploymentsPage.managed'),
      isEmpty: (r) => !r.managed && !isSystem(r),
      sortValue: (r) => (r.managed ? 0 : 1),
      render: (r) =>
        isSystem(r) ? (
          <Link className="deployments__link" to={`/environments/${id}/domains`}>
            <Badge tone="muted">{t('DeploymentsPage.managedViaDomains')}</Badge>
          </Link>
        ) : r.managed ? (
          <Badge tone="ok">{t('DeploymentsPage.managed')}</Badge>
        ) : (
          '–'
        ),
    },
  ]
  const busy = deploy.isPending || stop.isPending
  function rowActions(r: Row): RowActions {
    const details: MenuEntry = r.managed
      ? { label: t('DeploymentsPage.openDetails'), onSelect: () => navigate(`/environments/${id}/deployments/${r.managed!.id}`) }
      : { label: t('DeploymentsPage.showContainers'), onSelect: () => navigate(`/environments/${id}/containers?deployment=${encodeURIComponent(r.name)}`) }
    // the managed proxy is operated through Domains; only an ADMIN may act on it here
    if (!canWrite || (isSystem(r) && !isAdmin)) return { menu: [details] }
    if (r.managed) {
      // a VIEW-only grant on this deployment: the server would answer 403 to deploy and stop
      if (r.managed.canOperate === false) return { menu: [details] }
      return {
        primary: [
          { label: t('DeploymentsPage.deploy'), icon: Play, onSelect: () => startDeploy(r.managed!), disabled: busy },
          { label: t('DeploymentsPage.stop'), icon: Square, onSelect: () => openStop(r.managed!), disabled: busy },
        ],
        menu: [details],
      }
    }
    if (!canWriteHost) return { menu: [details] }
    return {
      primary: r.live && !r.live.managed
        ? [
            { label: t('DeploymentsPage.adopt'), icon: PackagePlus, onSelect: () => setAdopting(r.name) },
            {
              label: t('DeploymentsPage.remove'),
              icon: Trash2,
              danger: true,
              disabled: remove.isPending,
              onSelect: () => {
                setNotice(null)
                setRemoveError(null)
                setRemoving(r.name)
              },
            },
          ]
        : [],
      menu: [details],
    }
  }

  return (
    <section className="ui-page deployments">
      <PageHeader
        title={t('DeploymentsPage.deployments')}
        actions={
          canWriteHost ? (
            <Button variant="primary" onClick={() => setAdding(true)}>
              {t('DeploymentsPage.addDeployment')}
            </Button>
          ) : undefined
        }
      />
      {notice && (
        <p role={notice.tone === 'error' ? 'alert' : 'status'} className={notice.tone === 'error' ? 'ui-error' : 'deployments__notice'}>
          {notice.text}
        </p>
      )}
      <ResourceTable
        label={t('DeploymentsPage.deployments2')}
        columns={columns}
        rows={rows}
        rowKey={(r) => r.managed?.id ?? r.name}
        searchText={(r) => `${r.name} ${r.live?.workingDir ?? ''}`}
        defaultSort="name"
        rowActions={rowActions}
        rowLabel={(r) => r.name}
        emptyMessage={t('DeploymentsPage.noDeploymentsInThisEnvironment')}
        isPending={live.isPending || managed.isPending}
        error={loadError ? describeResourceError(loadError) : null}
        onRetry={() => failed.forEach((q) => void q.refetch())}
      />
      <StaleNotice
        query={{
          error: stale[0]?.error ?? null,
          data: stale,
          isFetching: stale.some((q) => q.isFetching),
          refetch: () => Promise.all(stale.map((q) => q.refetch())),
        }}
      />
      {adding && <AddDeploymentDialog hostId={id} onClose={() => setAdding(false)} />}
      {adopting && <AdoptDeploymentDialog hostId={id} project={adopting} onClose={() => setAdopting(null)} />}
      {stopping && (
        <ConfirmDialog
          title={t('DeploymentDetailPage.stopDeployment')}
          confirmLabel={t('DeploymentDetailPage.stop')}
          loading={stop.isPending}
          error={stopError}
          onConfirm={confirmStop}
          open onOpenChange={(open) => !open && closeStop()}
        >
          <Trans t={t} i18nKey="DeploymentDetailPage.stopNameItsContainersAre" values={{ name: stopping.name }} components={{ strong: <strong /> }} />
        </ConfirmDialog>
      )}
      {removing && (
        <ConfirmDialog
          title={t('DeploymentsPage.removeDeployment')}
          confirmLabel={t('DeploymentsPage.remove')}
          danger
          loading={remove.isPending}
          error={removeError}
          onConfirm={confirmRemove}
          open onOpenChange={(open) => !open && closeRemove()}
        >
          <Trans t={t} i18nKey="DeploymentsPage.stopAndRemoveTheContainers" values={{ removing }} components={{ strong: <strong />, code: <code /> }} />
          <Checkbox className="deployments__check" label={t('DeploymentsPage.alsoRemoveVolumes')} checked={removeVolumes} onChange={(e) => setRemoveVolumes(e.target.checked)} />
          {removeVolumes ? t('DeploymentsPage.dataInItsVolumesWill') : t('DeploymentsPage.itsVolumesAreKept')}
        </ConfirmDialog>
      )}
    </section>
  )
}
