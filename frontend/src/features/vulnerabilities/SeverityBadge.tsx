import { Link } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { Badge } from '../../shared/ui/index.ts'
import type { Severity, SeverityCounts, SummaryEntry } from './api.ts'
import './SeverityBadge.css'

const ORDER: { severity: Severity; key: keyof SeverityCounts; tone: 'bad' | 'warn' | 'info' | 'muted' }[] = [
  { severity: 'CRITICAL', key: 'critical', tone: 'bad' },
  { severity: 'HIGH', key: 'high', tone: 'bad' },
  { severity: 'MEDIUM', key: 'medium', tone: 'warn' },
  { severity: 'LOW', key: 'low', tone: 'info' },
  { severity: 'UNKNOWN', key: 'unknown', tone: 'muted' },
]

/**
 * The worst severity of a container, image or deployment with its count, linking to the Vulnerabilities page.
 * A failed scan shows a neutral "scan failed" badge; nothing for what is unscanned or has no findings.
 */
export function SeverityBadge({
  hostId,
  entry,
  subject,
  target,
}: {
  hostId: string
  entry: SummaryEntry | undefined
  subject: string
  /** What the page should open and highlight: `?container=`, `?image=` or `?deployment=` with this id. */
  target?: { kind: 'container' | 'image' | 'deployment'; id: string }
}) {
  const { t } = useTranslation('vulnerabilities')
  if (!entry || entry.status === 'NOT_SCANNED') return null
  const to = `/environments/${hostId}/vulnerabilities${target ? `?${target.kind}=${encodeURIComponent(target.id)}` : ''}`

  if (entry.status === 'FAILED') {
    return (
      <Link className="severity-badge" to={to} aria-label={t('SeverityBadge.scanFailedFor', { name: subject })}>
        <Badge tone="muted">{t('SeverityBadge.scanFailed')}</Badge>
      </Link>
    )
  }

  const worst = ORDER.find((o) => entry.counts[o.key] > 0)
  if (!worst) return null
  const count = entry.counts[worst.key]
  const label = t(`SeverityBadge.severity.${worst.severity}`)
  return (
    <Link className="severity-badge" to={to} aria-label={t('SeverityBadge.findingsFor', { count, label, name: subject })}>
      <Badge tone={worst.tone}>
        {label} {count}
      </Badge>
    </Link>
  )
}
