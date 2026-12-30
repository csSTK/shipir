import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ApiError, apiFetch } from '../../shared/api/client.ts'
import { useHosts } from '../hosts/api.ts'

export type ScanState = 'OK' | 'FAILED' | 'NOT_SCANNED'
export type Severity = 'CRITICAL' | 'HIGH' | 'MEDIUM' | 'LOW' | 'UNKNOWN'
export type HintKind = 'NEWER_IMAGE_AVAILABLE' | 'FIX_AVAILABLE' | 'NO_FIX_YET'

export interface SeverityCounts {
  critical: number
  high: number
  medium: number
  low: number
  unknown: number
}

/** One CVE in one package; `hint.kind` drives the advice, `hint.text` is the server's English fallback. */
export interface Finding {
  cveId: string
  severity: Severity
  packageName: string
  installedVersion: string
  fixedVersion: string | null
  primaryUrl: string | null
  title: string | null
  hint: { kind: HintKind; text: string }
}

/** One running container with the scan state of its image; `stale`: FAILED, findings are those of the last good scan. */
export interface ContainerVulnerabilities {
  containerId: string
  name: string
  image: string
  imageId: string
  deploymentId: string | null
  deploymentName: string | null
  status: ScanState
  errorCode: string | null
  scannedAt: string | null
  dbVersion: string | null
  truncated: boolean
  stale: boolean
  counts: SeverityCounts
  findings: Finding[]
}

/** `GET /api/hosts/{id}/vulnerabilities`. */
export interface VulnerabilityReport {
  hostId: string
  scanEnabled: boolean
  /** A Scan now or the daily run holds the host: more results may still arrive. */
  scanRunning: boolean
  containers: ContainerVulnerabilities[]
}

const REPORT_REFRESH_MS = 5_000

export const vulnerabilitiesKey = (hostId: string) => ['hosts', hostId, 'vulnerabilities'] as const

/**
 * The report; polls every 5 s while it says a scan is running. A failed poll keeps the last report, so polling goes on;
 * it stops for good only when the report is gone or no longer allowed.
 */
export function useVulnerabilityReport(hostId: string) {
  return useQuery({
    queryKey: vulnerabilitiesKey(hostId),
    queryFn: () => apiFetch<VulnerabilityReport>(`/hosts/${hostId}/vulnerabilities`),
    refetchInterval: ({ state }) => {
      const gone = state.error instanceof ApiError && (state.error.status === 403 || state.error.status === 404)
      return state.data?.scanRunning && !gone ? REPORT_REFRESH_MS : false
    },
  })
}

/**
 * `POST .../scan` answers 202: the scan runs in the background. 409 `SCAN_DISABLED` / `SCAN_RUNNING`, 403 without OPERATE.
 * The host is the mutation variable, so an answer that arrives after a switch of environment still applies to its own.
 */
export function useScanNow() {
  const queryClient = useQueryClient()
  const refresh = (hostId: string) => void queryClient.invalidateQueries({ queryKey: vulnerabilitiesKey(hostId) })
  return useMutation({
    mutationFn: (hostId: string) => apiFetch<void>(`/hosts/${hostId}/vulnerabilities/scan`, { method: 'POST' }),
    onSuccess: async (_, hostId) => {
      const queryKey = vulnerabilitiesKey(hostId)
      // The server holds the host before it answers 202. Saying so here keeps the polling alive even if the next
      // request fails; an answer still in flight from before the scan must not overwrite it.
      await queryClient.cancelQueries({ queryKey, exact: true })
      queryClient.setQueryData<VulnerabilityReport>(queryKey, (old) => old && { ...old, scanRunning: true })
      refresh(hostId)
    },
    onError: (error, hostId) => {
      if (error instanceof ApiError && error.code === 'SCAN_RUNNING') refresh(hostId)
    },
  })
}

export function totalFindings(counts: SeverityCounts): number {
  return counts.critical + counts.high + counts.medium + counts.low + counts.unknown
}

/** Scan error codes with an explanation of their own: ours and the Docker codes a scan can end with. */
const KNOWN_ERROR_CODES = [
  'CACHE_VOLUME_NOT_OWNED',
  'SCAN_TIMEOUT',
  'SCAN_EXIT_CODE',
  'REPORT_UNPARSEABLE',
  'REPORT_TRUNCATED',
  'HOST_CREDENTIALS_UNAVAILABLE',
  'UNREACHABLE',
  'TIMEOUT',
  'TLS_ERROR',
  'PERMISSION_DENIED',
  'PULL_FAILED',
  'START_FAILED',
]

/** What a failed scan's error code means, in plain language; the raw code stays secondary detail. */
export function describeScanError(code: string | null, t: (key: string) => string): string {
  return code && KNOWN_ERROR_CODES.includes(code) ? t(`VulnerabilitiesPage.scanError.${code}`) : t('VulnerabilitiesPage.scanError.unknown')
}

/** What a badge needs of one container, image or deployment: its scan state and counts. */
export interface SummaryEntry {
  status: ScanState
  errorCode: string | null
  counts: SeverityCounts
}

/** `GET /api/hosts/{id}/vulnerabilities/summary`: counts only for what the caller may see. */
export interface VulnerabilitySummary {
  scanEnabled: boolean
  containers: (SummaryEntry & { containerId: string; imageId: string; deploymentId: string | null })[]
  images: (SummaryEntry & { imageId: string })[]
  deployments: (SummaryEntry & { deploymentId: string; name: string })[]
}

export const vulnerabilitySummaryKey = (hostId: string) => ['hosts', hostId, 'vulnerabilities', 'summary'] as const

/**
 * The summary for the badges. It is only requested once the environment is known to have scanning on
 * (`vulnerabilityScanEnabled` of the host list, usually cached already); a load error just means no badges.
 */
export function useVulnerabilitySummary(hostId: string) {
  const hosts = useHosts()
  const known = Array.isArray(hosts.data) ? hosts.data.find((h) => h.id === hostId) : undefined
  const query = useQuery({
    queryKey: vulnerabilitySummaryKey(hostId),
    queryFn: () => apiFetch<VulnerabilitySummary>(`/hosts/${hostId}/vulnerabilities/summary`),
    enabled: known?.vulnerabilityScanEnabled === true,
    retry: false,
    refetchOnWindowFocus: false,
  })
  // A disabled query keeps its cached data, so a host that was switched off must hide the badges at once.
  return known?.vulnerabilityScanEnabled === true && query.data?.scanEnabled ? query.data : undefined
}
