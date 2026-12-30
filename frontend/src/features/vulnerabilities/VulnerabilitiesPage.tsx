import { useEffect, useRef, useState } from 'react'
import { ChevronRight, ShieldCheck } from 'lucide-react'
import type { TFunction } from 'i18next'
import { useTranslation } from 'react-i18next'
import { Link, useParams, useSearchParams } from 'react-router-dom'
import { ApiError } from '../../shared/api/client.ts'
import { formatDateTime } from '../../shared/i18n/format.ts'
import { Badge, Button, EmptyState, PageHeader, Skeleton, type BadgeTone } from '../../shared/ui/index.ts'
import { useCurrentUser } from '../auth/index.ts'
import { VulnerabilityScanDialog, useHosts } from '../hosts/index.ts'
import { describeResourceError } from '../hosts/format.ts'
import {
  describeScanError,
  useScanNow,
  useVulnerabilityReport,
  type ContainerVulnerabilities,
  type Finding,
  type Severity,
  type SeverityCounts,
} from './api.ts'
import './VulnerabilitiesPage.css'

const SEVERITIES: { severity: Severity; key: keyof SeverityCounts; tone: BadgeTone }[] = [
  { severity: 'CRITICAL', key: 'critical', tone: 'bad' },
  { severity: 'HIGH', key: 'high', tone: 'bad' },
  { severity: 'MEDIUM', key: 'medium', tone: 'warn' },
  { severity: 'LOW', key: 'low', tone: 'info' },
  { severity: 'UNKNOWN', key: 'unknown', tone: 'muted' },
]
const SEVERITY_ORDER = SEVERITIES.map((s) => s.severity)

/** Advisory links come from a third-party feed: only http(s) URLs become links. */
function safeHref(url: string | null): string | null {
  if (!url) return null
  try {
    const { protocol } = new URL(url)
    return protocol === 'https:' || protocol === 'http:' ? url : null
  } catch {
    return null
  }
}

function Advice({ finding, hostId, container }: { finding: Finding; hostId: string; container: ContainerVulnerabilities }) {
  const { t } = useTranslation('vulnerabilities')
  switch (finding.hint.kind) {
    case 'NEWER_IMAGE_AVAILABLE': {
      const to = container.deploymentId
        ? `/environments/${hostId}/deployments/${container.deploymentId}`
        : `/environments/${hostId}/images`
      return (
        <span>
          {t('VulnerabilitiesPage.newerImage')}{' '}
          <Link to={to}>{container.deploymentId ? t('VulnerabilitiesPage.goToDeployment') : t('VulnerabilitiesPage.goToImages')}</Link>
        </span>
      )
    }
    case 'FIX_AVAILABLE':
      return (
        <span>
          {t('VulnerabilitiesPage.fixedIn', { package: finding.packageName, version: finding.fixedVersion ?? '' })}
        </span>
      )
    default:
      return <span>{t('VulnerabilitiesPage.noFixYet')}</span>
  }
}

function FindingsTable({ container, hostId }: { container: ContainerVulnerabilities; hostId: string }) {
  const { t } = useTranslation('vulnerabilities')
  const findings = [...container.findings].sort(
    (a, b) => SEVERITY_ORDER.indexOf(a.severity) - SEVERITY_ORDER.indexOf(b.severity) || a.cveId.localeCompare(b.cveId),
  )
  return (
    <div className="vuln__findings">
      {container.truncated && <p className="vuln__note">{t('VulnerabilitiesPage.truncated')}</p>}
      <table className="vuln__table">
        <thead>
          <tr>
            <th scope="col">{t('VulnerabilitiesPage.cve')}</th>
            <th scope="col">{t('VulnerabilitiesPage.severity')}</th>
            <th scope="col">{t('VulnerabilitiesPage.package')}</th>
            <th scope="col">{t('VulnerabilitiesPage.installed')}</th>
            <th scope="col">{t('VulnerabilitiesPage.fixed')}</th>
            <th scope="col">{t('VulnerabilitiesPage.advice')}</th>
          </tr>
        </thead>
        <tbody>
          {findings.map((f) => {
            const href = safeHref(f.primaryUrl)
            return (
              <tr key={`${f.cveId}:${f.packageName}:${f.installedVersion}`}>
                <td>
                  {href ? (
                    <a href={href} target="_blank" rel="noopener noreferrer" className="vuln__mono">
                      {f.cveId}
                    </a>
                  ) : (
                    <span className="vuln__mono">{f.cveId}</span>
                  )}
                  {f.title && <p className="vuln__cve-title">{f.title}</p>}
                </td>
                <td>{t(`VulnerabilitiesPage.severityName.${f.severity}`)}</td>
                <td className="vuln__mono">{f.packageName}</td>
                <td className="vuln__mono">{f.installedVersion}</td>
                <td className="vuln__mono">{f.fixedVersion ?? '–'}</td>
                <td>
                  <Advice finding={f} hostId={hostId} container={container} />
                </td>
              </tr>
            )
          })}
        </tbody>
      </table>
    </div>
  )
}

function StatusBadges({ c }: { c: ContainerVulnerabilities }) {
  const { t } = useTranslation('vulnerabilities')
  const counts = SEVERITIES.filter((s) => c.counts[s.key] > 0).map((s) => (
    <Badge key={s.severity} tone={s.tone}>
      {t('VulnerabilitiesPage.count', { count: c.counts[s.key], severity: t(`VulnerabilitiesPage.severityName.${s.severity}`) })}
    </Badge>
  ))
  if (c.status === 'NOT_SCANNED') return <Badge tone="muted">{t('VulnerabilitiesPage.notScanned')}</Badge>
  if (c.status === 'FAILED') {
    return (
      <>
        <Badge tone="bad">{t('VulnerabilitiesPage.scanFailed')}</Badge>
        {c.stale && counts}
      </>
    )
  }
  return counts.length > 0 ? <>{counts}</> : <Badge tone="ok">{t('VulnerabilitiesPage.noneFound')}</Badge>
}

/** A deep link (`?container=`, `?image=`, `?deployment=`) selects the rows it names. */
function matchesTarget(c: ContainerVulnerabilities, params: URLSearchParams): boolean {
  const container = params.get('container')
  const image = params.get('image')
  const deployment = params.get('deployment')
  if (container) return c.containerId === container
  if (image) return c.imageId === image
  if (deployment) return c.deploymentId === deployment
  return false
}

function prefersReducedMotion(): boolean {
  return typeof window.matchMedia === 'function' && window.matchMedia('(prefers-reduced-motion: reduce)').matches
}

function ContainerRow({
  c,
  hostId,
  isAdmin,
  highlighted,
  reveal,
}: {
  c: ContainerVulnerabilities
  hostId: string
  isAdmin: boolean
  /** Opened by a deep link: expanded and marked. */
  highlighted: boolean
  /** The first such row: scrolled to and focused. */
  reveal: boolean
}) {
  const { t } = useTranslation('vulnerabilities')
  const expandable = c.findings.length > 0
  const [open, setOpen] = useState(highlighted && expandable)
  const panelId = `vuln-${c.containerId}`
  const item = useRef<HTMLLIElement>(null)

  useEffect(() => {
    if (!reveal || !item.current) return
    const focusable = item.current.querySelector<HTMLElement>('button') ?? item.current
    focusable.focus({ preventScroll: true })
    item.current.scrollIntoView?.({ block: 'center', behavior: prefersReducedMotion() ? 'auto' : 'smooth' })
  }, [reveal])

  return (
    <li ref={item} tabIndex={-1} className={highlighted ? 'vuln__item vuln__item--target' : 'vuln__item'}>
      <div className="vuln__row">
        {expandable ? (
          <button
            type="button"
            className="vuln__toggle"
            aria-expanded={open}
            aria-controls={panelId}
            aria-label={t('VulnerabilitiesPage.showFindings', { name: c.name })}
            onClick={() => setOpen((o) => !o)}
          >
            <ChevronRight size={16} strokeWidth={1.75} aria-hidden="true" className="vuln__chevron" />
          </button>
        ) : (
          <span className="vuln__toggle-spacer" aria-hidden="true" />
        )}
        <div className="vuln__who">
          <strong className="vuln__name">{c.name}</strong>
          <span className="vuln__image vuln__mono">{c.image}</span>
        </div>
        <div className="vuln__status">
          <StatusBadges c={c} />
        </div>
        <p className="vuln__scanned">
          {c.scannedAt ? t('VulnerabilitiesPage.scannedAt', { when: formatDateTime(c.scannedAt) }) : null}
          {c.dbVersion ? ` · ${t('VulnerabilitiesPage.dbVersion', { version: c.dbVersion })}` : null}
        </p>
      </div>
      {c.status === 'FAILED' && (
        <p className="vuln__note vuln__note--bad">
          {c.stale ? t('VulnerabilitiesPage.failedStale') : t('VulnerabilitiesPage.failedNoData')}{' '}
          {describeScanError(c.errorCode, t)}
          {isAdmin && c.errorCode === 'CACHE_VOLUME_NOT_OWNED' && (
            <>
              {' '}
              <Link to={`/environments/${hostId}/volumes`}>{t('VulnerabilitiesPage.openVolumes')}</Link>
            </>
          )}
          {c.errorCode && (
            <details className="vuln__details">
              <summary>{t('VulnerabilitiesPage.technicalDetails')}</summary>
              <span className="vuln__code">{c.errorCode}</span>
            </details>
          )}
        </p>
      )}
      {expandable && (
        <div id={panelId} hidden={!open}>
          {open && <FindingsTable container={c} hostId={hostId} />}
        </div>
      )}
    </li>
  )
}

function loadError(error: unknown, t: (key: string) => string): string {
  if (error instanceof ApiError) {
    if (error.status === 403) return t('VulnerabilitiesPage.noAccess')
    if (error.status === 404 || error.status === 502) return describeResourceError(error)
  }
  return t('VulnerabilitiesPage.couldNotLoad')
}

/** The wait of a Scan now cooldown, from `Retry-After`: whole minutes from one minute on (rounded up), else seconds. */
function cooldownMessage(seconds: number | undefined, t: TFunction<'vulnerabilities'>): string {
  if (seconds === undefined) return t('VulnerabilitiesPage.cooldownSoon')
  if (seconds < 60) return t('VulnerabilitiesPage.cooldownSeconds', { count: Math.max(1, seconds) })
  return t('VulnerabilitiesPage.cooldownMinutes', { count: Math.ceil(seconds / 60) })
}

function scanError(error: unknown, t: TFunction<'vulnerabilities'>): string {
  if (error instanceof ApiError) {
    if (error.code === 'SCAN_COOLDOWN') return cooldownMessage(error.retryAfterSeconds, t)
    if (error.code === 'SCAN_RUNNING') return t('VulnerabilitiesPage.alreadyRunning')
    if (error.code === 'SCAN_DISABLED') return t('VulnerabilitiesPage.scanOff')
    if (error.status === 403) return t('VulnerabilitiesPage.notAllowed')
  }
  return t('VulnerabilitiesPage.couldNotStart')
}

/** `/environments/:id/vulnerabilities`: CVEs of the images of the running containers, with how to fix them. */
export function VulnerabilitiesPage() {
  const { t } = useTranslation('vulnerabilities')
  const { id = '' } = useParams()
  const { data: user } = useCurrentUser()
  const [params] = useSearchParams()
  const [enabling, setEnabling] = useState(false)
  const isAdmin = user?.role === 'ADMIN'
  const hosts = useHosts()
  // Scanning needs OPERATE on the host itself (as host-level writes elsewhere): fail closed until the host list says so.
  const canScan =
    (user?.role === 'ADMIN' || user?.role === 'OPERATOR') && hosts.data?.find((h) => h.id === id)?.canOperate === true
  const report = useVulnerabilityReport(id)
  const scan = useScanNow()
  const running = report.data?.scanRunning === true
  /** Whether a scan was seen ending on this environment, which is then announced until the next one starts. */
  const [seen, setSeen] = useState({ id, running, finished: false })
  if (seen.id !== id || seen.running !== running) {
    setSeen({ id, running, finished: seen.id === id && seen.running && !running })
  }
  const resetScan = scan.reset
  useEffect(() => resetScan(), [id, resetScan])
  // Why an earlier click failed no longer matters once a scan runs, and must not hide that it does. "Already running"
  // stays: it is the answer to the click that found that scan.
  const failure = scan.error
  useEffect(() => {
    if (running && failure && !(failure instanceof ApiError && failure.code === 'SCAN_RUNNING')) resetScan()
  }, [running, failure, resetScan])
  // "Already running" is no longer true once that scan has been seen to end.
  const startError =
    scan.isError && !(seen.finished && scan.error instanceof ApiError && scan.error.code === 'SCAN_RUNNING') ? scan.error : null

  function start() {
    setSeen((s) => ({ ...s, finished: false }))
    scan.mutate(id)
  }

  const data = report.data
  const firstTarget = data?.containers.find((c) => matchesTarget(c, params))?.containerId
  const nothingScanned = data?.scanEnabled && data.containers.length > 0 && data.containers.every((c) => c.status === 'NOT_SCANNED')
  return (
    <section className="ui-page vuln">
      <PageHeader
        title={t('VulnerabilitiesPage.vulnerabilities')}
        subtitle={t('VulnerabilitiesPage.subtitle')}
        actions={
          canScan &&
          data?.scanEnabled && (
            <Button variant="primary" loading={scan.isPending} disabled={running} onClick={start}>
              {t('VulnerabilitiesPage.scanNow')}
            </Button>
          )
        }
      />
      {startError && (
        <p role="alert" className="vuln__error">
          {scanError(startError, t)}
        </p>
      )}
      {/* Always present, so screen readers hear what appears in it. */}
      <div role="status" className="vuln__live">
        {running && !startError && <p className="vuln__pending">{t('VulnerabilitiesPage.scanRunning')}</p>}
        {seen.finished && (
          <p className="vuln__pending">
            {report.data?.containers.some((c) => c.status === 'FAILED')
              ? t('VulnerabilitiesPage.scanFinishedWithFailures')
              : t('VulnerabilitiesPage.scanFinished')}
          </p>
        )}
      </div>
      {report.isPending && (
        <div className="vuln__skeleton">
          <Skeleton height="4rem" />
          <Skeleton height="4rem" />
        </div>
      )}
      {report.isError && (
        <div className="vuln__error-block">
          <p role="alert" className="vuln__error">
            {loadError(report.error, t)}
          </p>
          <Button onClick={() => void report.refetch()}>{t('VulnerabilitiesPage.retry')}</Button>
        </div>
      )}
      {data && !data.scanEnabled && (
        <EmptyState
          icon={ShieldCheck}
          title={t('VulnerabilitiesPage.disabledTitle')}
          description={isAdmin ? t('VulnerabilitiesPage.disabledDescriptionAdmin') : t('VulnerabilitiesPage.disabledDescription')}
          action={
            isAdmin ? (
              <Button variant="primary" onClick={() => setEnabling(true)}>
                {t('VulnerabilitiesPage.enableScanning')}
              </Button>
            ) : undefined
          }
        />
      )}
      {data?.scanEnabled && data.containers.length === 0 && (
        <EmptyState icon={ShieldCheck} title={t('VulnerabilitiesPage.noContainers')} />
      )}
      {nothingScanned && !running && (
        <p className="vuln__pending">{canScan ? t('VulnerabilitiesPage.noScanYetCanScan') : t('VulnerabilitiesPage.noScanYet')}</p>
      )}
      {data?.scanEnabled && data.containers.length > 0 && (
        <ul className="vuln__list" aria-label={t('VulnerabilitiesPage.containers')}>
          {data.containers.map((c) => (
            <ContainerRow
              key={c.containerId}
              c={c}
              hostId={id}
              isAdmin={isAdmin}
              highlighted={matchesTarget(c, params)}
              reveal={c.containerId === firstTarget}
            />
          ))}
        </ul>
      )}
      <VulnerabilityScanDialog env={{ id, name: hosts.data?.find((h) => h.id === id)?.name ?? '' }} enabled={false} open={enabling} onClose={() => setEnabling(false)} />
    </section>
  )
}
