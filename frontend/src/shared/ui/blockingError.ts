import { ApiError } from '../api/client.ts'

/**
 * The error that has to replace a query's content, or null when the content stays: any error while there is
 * no data, and a 403 or 404 even with cached data (access revoked, resource gone). Any other failed refetch
 * keeps the content mounted, so typed input survives; show a `StaleNotice` next to it.
 */
export function blockingError<E>({ error, data }: { error: E | null; data: unknown }): E | null {
  const gone = error instanceof ApiError && (error.status === 403 || error.status === 404)
  return data === undefined || gone ? error : null
}
