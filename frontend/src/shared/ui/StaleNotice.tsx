import { TriangleAlert } from 'lucide-react'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { blockingError } from './blockingError.ts'
import { Button } from './Button.tsx'
import './StaleNotice.css'

interface StaleQuery {
  error: unknown
  data: unknown
  isFetching: boolean
  /** Resolves when the request is over, with the query result (or one per query). */
  refetch: () => unknown
}

/**
 * Tells that a query's content could not be refreshed, with Retry. Always render it at the same place, also
 * while the data is fresh: the live region has to exist before its text to be announced. Put it after the
 * content, so nothing above moves; `sticky` keeps it in view while the content is scrolled. The text only
 * changes for the request Retry started, so automatic refetches are not announced again.
 */
export function StaleNotice({ query, sticky = false }: { query: StaleQuery; sticky?: boolean }) {
  const { t } = useTranslation('common')
  const stale = query.error != null && blockingError(query) === null
  const [attempt, setAttempt] = useState<'running' | 'failed' | null>(null)
  if (attempt && !stale) setAttempt(null)
  const busy = query.isFetching

  function retry() {
    if (busy || attempt === 'running') return
    setAttempt('running')
    void Promise.resolve(query.refetch()).then((result) => {
      const failed = [result].flat().some((r) => (r as { isError?: boolean } | undefined)?.isError)
      setAttempt(failed ? 'failed' : null)
    })
  }
  return (
    <div className={sticky ? 'stale-notice stale-notice--sticky' : 'stale-notice'} aria-live="polite" aria-atomic="true">
      {stale && (
        <div className="stale-notice__box">
          <TriangleAlert size={16} strokeWidth={1.75} aria-hidden="true" className="stale-notice__icon" />
          <p className="stale-notice__text">
            {attempt === 'running' ? t('StaleNotice.retrying') : attempt === 'failed' ? t('StaleNotice.stillFailing') : t('StaleNotice.text')}
          </p>
          {/* Not `loading`: that disables the button, which drops the focus. */}
          <Button variant="secondary" size="sm" aria-busy={busy || undefined} aria-disabled={busy || undefined} onClick={retry}>
            {busy && <span className="ui-btn__spinner" aria-hidden="true" />}
            {t('StaleNotice.retry')}
          </Button>
        </div>
      )}
    </div>
  )
}
