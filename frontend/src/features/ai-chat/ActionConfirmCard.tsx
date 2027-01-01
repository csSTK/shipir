import { Button, Badge, type BadgeTone } from '../../shared/ui/index.ts'
import type { ActionStatus, ToolCall } from './api.ts'
import { toolLabel } from './toolLabel.ts'
import { useTranslation } from 'react-i18next'
import i18n from 'i18next'
import { formatDateTime } from '../../shared/i18n/format.ts'

interface Props {
  call: ToolCall
  status: ActionStatus
  /** Hides Confirm/Reject (e.g. the ADMIN view of a shared chat). */
  readOnly?: boolean
  busy?: boolean
  error?: string | null
  onConfirm?: () => void
  onReject?: () => void
}

const STATUS_TONE: Record<ActionStatus, BadgeTone> = { PENDING: 'warn', CONFIRMED: 'ok', REJECTED: 'muted' }

const STATUS_LABEL: Record<ActionStatus, string> = {
  get PENDING() { return i18n.t('ai-chat:ActionConfirmCard.waitingForConfirmation') },
  get CONFIRMED() { return i18n.t('ai-chat:ActionConfirmCard.confirmed') },
  get REJECTED() { return i18n.t('ai-chat:ActionConfirmCard.rejected') },
}

/** Names of what the action acts on, looked up by the server; the keys are translated, unknown ones shown as is. */
const TARGET_LABELS: Record<string, string> = {
  get host() { return i18n.t('ai-chat:ActionConfirmCard.targetHost') },
  get deployment() { return i18n.t('ai-chat:ActionConfirmCard.targetDeployment') },
  get version() { return i18n.t('ai-chat:ActionConfirmCard.targetVersion') },
  get webhook() { return i18n.t('ai-chat:ActionConfirmCard.targetWebhook') },
  get credential() { return i18n.t('ai-chat:ActionConfirmCard.targetCredential') },
  get variables() { return i18n.t('ai-chat:ActionConfirmCard.targetVariables') },
}

/** The server sends a version as "<ISO instant> (<short sha>)"; show the instant in the user's locale. */
function targetValue(key: string, value: string): string {
  const m = key === 'version' ? /^(\S+)(?: \((.+)\))?$/.exec(value) : null
  if (!m || Number.isNaN(Date.parse(m[1]))) return value
  return m[2] ? `${formatDateTime(m[1])} (${m[2]})` : formatDateTime(m[1])
}

/** Parsed key/value pairs, or the raw text when the arguments are a string that is not a JSON object. */
function argumentEntries(raw: unknown): { entries: [string, string][]; rawText: string | null } {
  let value = raw
  if (typeof raw === 'string') {
    try {
      value = JSON.parse(raw)
    } catch {
      return { entries: [], rawText: raw.trim() === '' ? null : raw }
    }
  }
  if (!value || typeof value !== 'object') {
    return { entries: [], rawText: typeof raw === 'string' && raw.trim() !== '' ? raw : null }
  }
  const entries = Object.entries(value).map(([k, v]): [string, string] => [k, typeof v === 'string' ? v : JSON.stringify(v)])
  return { entries, rawText: null }
}

/** A write the assistant wants to run: shows what will happen and asks the user to confirm. */
export function ActionConfirmCard({ call, status, readOnly = false, busy = false, error = null, onConfirm, onReject }: Props) {
  const { t } = useTranslation('ai-chat')
  const { entries: args, rawText } = argumentEntries(call.arguments)
  const targetEntries = Object.entries(call.targets ?? {})
  return (
    <section className={`chat-card chat-card--${status.toLowerCase()}`} aria-label={t('ActionConfirmCard.actionToollabel', { toolLabel: toolLabel(call.name) })}>
      <div className="chat-card__head">
        <span className="chat-card__tool">{toolLabel(call.name)}</span>
        <Badge tone={STATUS_TONE[status]}>{STATUS_LABEL[status]}</Badge>
      </div>
      <p className="chat-card__desc">{call.description ?? t('ActionConfirmCard.runToollabel', { toolLabel: toolLabel(call.name) })}</p>
      {call.fromToolContent && (
        <p className="chat-card__notice" role="note">
          {t('ActionConfirmCard.thisProposalWasMadeAfter')}
        </p>
      )}
      {targetEntries.length > 0 && (
        <dl className="chat-card__args chat-card__args--targets">
          {targetEntries.map(([k, v]) => (
            <div key={k}>
              <dt>{Object.hasOwn(TARGET_LABELS, k) ? TARGET_LABELS[k] : k}</dt>
              <dd>{targetValue(k, v)}</dd>
            </div>
          ))}
        </dl>
      )}
      {args.length > 0 && (
        <dl className={`chat-card__args${targetEntries.length > 0 ? ' chat-card__args--secondary' : ''}`}>
          {args.map(([k, v]) => (
            <div key={k}>
              <dt>{k}</dt>
              <dd>{v}</dd>
            </div>
          ))}
        </dl>
      )}
      {rawText !== null && <pre className="chat-card__raw">{rawText}</pre>}
      {error && (
        <p role="alert" className="ui-error">
          {error}
        </p>
      )}
      {status === 'PENDING' && !readOnly && (
        <div className="chat-card__actions">
          <Button onClick={onReject} disabled={busy}>
            {t('ActionConfirmCard.reject')}
          </Button>
          <Button variant="primary" onClick={onConfirm} disabled={busy} loading={busy}>
            {t('ActionConfirmCard.confirm')}
          </Button>
        </div>
      )}
    </section>
  )
}
