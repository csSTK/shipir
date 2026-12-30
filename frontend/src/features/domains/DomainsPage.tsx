import { useEffect, useState } from 'react'
import { Link, useLocation, useParams } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { AlertTriangle, Lock } from 'lucide-react'
import { Badge, blockingError, Button, Card, PageHeader, Skeleton, StaleNotice, Switch, type BadgeTone } from '../../shared/ui/index.ts'
import { ApiError } from '../../shared/api/client.ts'
import { useCurrentUser } from '../auth/index.ts'
import { DeployOutput } from '../deployments/deploy-output/DeployOutput.tsx'
import type { RunOutcome } from '../deployments/deploy-output/useRunStream.ts'
import { useManagedProxy, useRefreshProxy, useSetupProxy, type ProxyInstance, type SetupBlockedReason } from './api.ts'
import { describeProxyError } from './domainErrors.ts'
import { useAdvancedMode } from './advancedMode.ts'
import { ProxySettingsPanel } from './ProxySettingsPanel.tsx'
import { ProxyConfigEditor } from './config/ProxyConfigEditor.tsx'
import { CERTIFICATES_ID } from './routes/PublishDialog.tsx'
import { CertificatesSection } from './certificates/CertificatesSection.tsx'
import { RoutesList } from './routes/RoutesList.tsx'
import { ProxySetupCard } from './ProxySetupCard.tsx'
import { RemoveProxyDialog } from './RemoveProxyDialog.tsx'
import './DomainsPage.css'

const STATUS_TONE: Record<string, BadgeTone> = { RUNNING: 'ok', STOPPED: 'muted', ERROR: 'bad' }

function Blocked({ reason, hostId }: { reason: SetupBlockedReason; hostId: string }) {
  const { t } = useTranslation('domains')
  return (
    <Card className="domains__panel">
      <span className="domains__icon domains__icon--warn" aria-hidden="true">
        <AlertTriangle size={20} strokeWidth={1.75} />
      </span>
      <h2 className="domains__panel-title">{t('DomainsPage.blockedTitle')}</h2>
      <p className="domains__panel-text">{reason === 'EXISTING_PROXY' ? t('DomainsPage.blockedExisting') : t('DomainsPage.blockedPorts')}</p>
      <div>
        <Button asChild>
          <Link to={`/environments/${hostId}/containers`}>{t('DomainsPage.openContainers')}</Link>
        </Button>
      </div>
    </Card>
  )
}

function ReadOnlyNotice() {
  const { t } = useTranslation('domains')
  return (
    <Card className="domains__panel">
      <span className="domains__icon" aria-hidden="true">
        <Lock size={20} strokeWidth={1.75} />
      </span>
      <h2 className="domains__panel-title">{t('DomainsPage.notSetUp')}</h2>
      <p className="domains__panel-text">{t('DomainsPage.adminOnly')}</p>
    </Card>
  )
}

interface ReadyProps {
  instance: ProxyInstance
  hostId: string
  isAdmin: boolean
  canPublish: boolean
  onRemoved: () => void
}

function Ready({ instance, hostId, isAdmin, canPublish, onRemoved }: ReadyProps) {
  const { t } = useTranslation('domains')
  const [advanced] = useAdvancedMode()
  const { hash } = useLocation()
  useEffect(() => {
    if (hash === `#${CERTIFICATES_ID}`) document.getElementById(CERTIFICATES_ID)?.scrollIntoView({ block: 'start' })
  }, [hash])
  const [removing, setRemoving] = useState(false)
  const status = instance.deploymentStatus
  const missingText = isAdmin ? t('DomainsPage.missingText') : t('DomainsPage.missingTextReader')
  return (
    <>
      <Card className="domains__panel">
        <div className="domains__ready-head">
          <h2 className="domains__panel-title">{instance.type === 'TRAEFIK' ? t('ProxySetupCard.traefik') : t('ProxySetupCard.caddy')}</h2>
          {status ? <Badge tone={STATUS_TONE[status] ?? 'muted'}>{t(`DomainsPage.status.${status}`)}</Badge> : <Badge tone="warn">{t('DomainsPage.status.MISSING')}</Badge>}
        </div>
        <p className="domains__panel-text">{status ? t('DomainsPage.readyText') : missingText}</p>
        {instance.redeployNeeded && (
          <p role="status" className="domains__pending">
            {t('DomainsPage.redeployNeeded')}
          </p>
        )}
        {(status || isAdmin) && (
          <div className="domains__actions">
            {status && (
              <Button asChild>
                <Link to={`/environments/${hostId}/deployments/${instance.deploymentId}`}>{t('DomainsPage.openDeployment')}</Link>
              </Button>
            )}
            {isAdmin && (
              <Button variant="danger" onClick={() => setRemoving(true)}>
                {t('DomainsPage.remove')}
              </Button>
            )}
          </div>
        )}
      </Card>
      {removing && <RemoveProxyDialog hostId={hostId} deploymentMissing={!status} onClose={() => setRemoving(false)} onRemoved={onRemoved} />}
      <RoutesList hostId={hostId} canPublish={canPublish} />
      {advanced && isAdmin && <ProxySettingsPanel hostId={hostId} instance={instance} />}
      {isAdmin && <ProxyConfigEditor hostId={hostId} />}
      <div id={CERTIFICATES_ID} className="domains__anchor">
        <CertificatesSection hostId={hostId} isAdmin={isAdmin} />
      </div>
    </>
  )
}

/** `/environments/:id/domains`: set up the managed reverse proxy and (later) publish containers on domains. */
export function DomainsPage() {
  const { id = '' } = useParams()
  // Keyed by environment: the setup run, typed credentials and other view state never carry over to another one.
  return <EnvironmentDomains key={id} id={id} />
}

function EnvironmentDomains({ id }: { id: string }) {
  const { t } = useTranslation('domains')
  const { data: user } = useCurrentUser()
  const proxy = useManagedProxy(id)
  const { data, isPending, refetch } = proxy
  const setup = useSetupProxy(id)
  const refresh = useRefreshProxy(id)
  const [runId, setRunId] = useState<string | null>(null)
  const [outcome, setOutcome] = useState<RunOutcome | null>(null)
  // the run whose end has been followed by a re-read of the state (settled, successfully or not)
  const [rereadRunId, setRereadRunId] = useState<string | null>(null)
  // that re-read failed: a cached "no proxy" stays unconfirmed until a later read succeeds
  const [rereadFailed, setRereadFailed] = useState(false)
  if (rereadFailed && proxy.isSuccess) setRereadFailed(false)
  const unconfirmed = runId !== null && rereadFailed && !data?.instance
  const loadFailed = blockingError(proxy) !== null || unconfirmed
  const [advanced, setAdvanced, advancedReady] = useAdvancedMode()
  const isAdmin = user?.role === 'ADMIN'
  const canPublish = isAdmin || user?.role === 'OPERATOR'
  // after a removal nothing of an earlier setup run or attempt is left on the page
  const forgetSetup = () => {
    setRunId(null)
    setOutcome(null)
    setup.reset()
  }

  let body
  if (isPending) {
    body = (
      <div role="status" aria-label={t('DomainsPage.loading')} aria-busy="true" className="domains__stack">
        <Skeleton height="10rem" />
      </div>
    )
  } else if (loadFailed || !data) {
    body = (
      <div className="domains__stack">
        <p role="alert" className="domains__error">
          {t('DomainsPage.loadFailed')}
        </p>
        <div>
          <Button onClick={() => void refetch()}>{t('DomainsPage.retry')}</Button>
        </div>
      </div>
    )
  } else if (data.instance) {
    body = <Ready instance={data.instance} hostId={id} isAdmin={isAdmin} canPublish={canPublish} onRemoved={forgetSetup} />
  } else if (data.setupBlockedReason && data.setupBlockedReason !== 'UNKNOWN') {
    body = <Blocked reason={data.setupBlockedReason} hostId={id} />
  } else if (!isAdmin) {
    body = <ReadOnlyNotice />
  } else {
    body = (
      <ProxySetupCard
        busy={setup.isPending}
        error={setup.isError ? describeProxyError(setup.error) : null}
        onSubmit={(request) =>
          setup.mutate(request, {
            onSuccess: (result) => {
              setOutcome(null)
              if (result.runId) setRunId(result.runId)
              else void refresh()
            },
            // The server knows better (a proxy appeared or ports got busy): show the state it reports.
            onError: (error) => {
              if (error instanceof ApiError && (error.code === 'PROXY_EXISTS' || error.code === 'PROXY_SETUP_BLOCKED')) void refresh()
            },
          })
        }
      />
    )
  }

  if (runId && data) {
    // The output never hides the proxy state. Without a proxy, the setup form (or the load error) only follows once the
    // state has been re-read after the run: until then the cached "no proxy" may be outdated.
    const showState = !!data.instance || rereadRunId === runId
    body = (
      <>
        <DeployOutput
          title={t('DomainsPage.setupRunTitle')}
          runId={runId}
          onFinished={(result) => {
            setOutcome(result)
            void refetch().then((reread) => {
              setRereadFailed(reread.isError)
              setRereadRunId(runId)
            })
          }}
        />
        {outcome === 'FAILED' && (
          <p role="alert" className="domains__error">
            {t('DomainsPage.setupFailed')}
          </p>
        )}
        {showState && body}
      </>
    )
  }

  return (
    <section className="ui-page domains">
      <PageHeader
        title={t('DomainsPage.title')}
        subtitle={t('DomainsPage.subtitle')}
        actions={!loadFailed && data?.instance && advancedReady ? <Switch label={t('DomainsPage.advancedMode')} checked={advanced} onChange={(e) => setAdvanced(e.target.checked)} /> : undefined}
      />
      {body}
      {!unconfirmed && <StaleNotice query={proxy} sticky />}
    </section>
  )
}
