import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { apiFetch } from '../../shared/api/client.ts'

export type ProxyType = 'TRAEFIK' | 'CADDY'
export type CertMode = 'ACME_HTTP' | 'ACME_DNS' | 'INTERNAL' | 'CUSTOM'
export type SetupBlockedReason = 'EXISTING_PROXY' | 'PORTS_IN_USE' | 'UNKNOWN'

/** The managed proxy of a host. `deploymentStatus` is null when its deployment no longer exists. */
export interface ProxyInstance {
  type: ProxyType
  acmeEmail: string | null
  defaultCertMode: CertMode
  dnsProvider: string | null
  dnsCredentialsHint: string | null
  deploymentId: string
  deploymentStatus: 'STOPPED' | 'RUNNING' | 'ERROR' | null
  /** ADMIN only: the running proxy may differ from what a deploy would start. */
  redeployNeeded?: boolean
}

/** `GET /api/hosts/{id}/proxy/managed`: the instance, or null together with why a setup is not possible. */
export interface ProxyManaged {
  instance: ProxyInstance | null
  setupBlockedReason: SetupBlockedReason | null
  /** Without an instance: volumes a removed proxy left on the Docker host (ADMIN only). */
  keptVolumes?: string[]
}

export interface ProxySetupRequest {
  type: ProxyType
  acmeEmail?: string
  defaultCertMode: CertMode
}

export interface ProxySetupResult {
  instance: ProxyInstance
  /** Deployment run streamed on `/topic/deployments/{runId}`; null when nothing was redeployed. */
  runId: string | null
}

const proxyKey = (hostId: string) => ['hosts', hostId, 'proxy', 'managed'] as const

export interface ManagedProxyOptions {
  enabled?: boolean
  /** Per-observer overrides; unset means the app-wide query defaults. */
  retry?: boolean
  refetchOnWindowFocus?: boolean
}

/**
 * The managed proxy of a host. The Domains page, the publish dialogs and the deployment wizard share this cache entry;
 * the wizard passes `retry: false` and `refetchOnWindowFocus: false` as it always has.
 */
export function useManagedProxy(hostId: string, options: ManagedProxyOptions = {}) {
  return useQuery({
    queryKey: proxyKey(hostId),
    queryFn: () => apiFetch<ProxyManaged>(`/hosts/${hostId}/proxy/managed`),
    enabled: options.enabled ?? true,
    ...(options.retry !== undefined && { retry: options.retry }),
    ...(options.refetchOnWindowFocus !== undefined && { refetchOnWindowFocus: options.refetchOnWindowFocus }),
  })
}

export function useSetupProxy(hostId: string) {
  return useMutation({
    mutationFn: (request: ProxySetupRequest) =>
      apiFetch<ProxySetupResult>(`/hosts/${hostId}/proxy/managed`, { method: 'POST', body: request }),
  })
}

/**
 * `DELETE /hosts/{id}/proxy/managed`: removes the proxy with its deployment, routes and settings. `onRemoved` runs even
 * when the caller has unmounted meanwhile. The state is re-read after a failure too, which may have removed a part.
 * After a success the cached proxy is dropped before the re-read, so it is never shown as present if that one fails.
 */
export function useRemoveProxy(hostId: string, onRemoved: () => void) {
  const queryClient = useQueryClient()
  const refresh = () => queryClient.invalidateQueries({ queryKey: proxyKey(hostId) })
  return useMutation({
    mutationFn: () => apiFetch<void>(`/hosts/${hostId}/proxy/managed`, { method: 'DELETE' }),
    onSuccess: () => {
      // reset, not invalidate: nothing is guessed either, the page is loading until the server has answered
      const reread = queryClient.resetQueries({ queryKey: proxyKey(hostId) })
      // routes and raw configuration belonged to the removed proxy: a later setup must not show them
      for (const part of ['routes', 'config']) queryClient.removeQueries({ queryKey: ['hosts', hostId, 'proxy', part] })
      for (const list of ['deployments', 'managed-deployments']) void queryClient.invalidateQueries({ queryKey: ['hosts', hostId, list] })
      onRemoved()
      return reread
    },
    onError: () => void refresh(),
  })
}

/** Re-reads the proxy state, e.g. after the setup run finished. */
export function useRefreshProxy(hostId: string) {
  const queryClient = useQueryClient()
  return () => queryClient.invalidateQueries({ queryKey: proxyKey(hostId) })
}

export interface ProxyUpdateRequest {
  acmeEmail?: string
  defaultCertMode?: CertMode
  dnsProvider?: string
  /** Variable name -> secret value. Non-empty replaces all stored credentials; omitted keeps them. */
  dnsCredentials?: Record<string, string>
  removeDnsCredentials?: boolean
}

/** `PUT /hosts/{id}/proxy/managed`: changes the proxy settings; `runId` is set when the proxy was redeployed. */
export function useUpdateProxy(hostId: string) {
  const queryClient = useQueryClient()
  // gcTime 0: the request can hold DNS credentials and must not linger in the mutation cache.
  return useMutation({
    gcTime: 0,
    mutationFn: (request: ProxyUpdateRequest) => apiFetch<ProxySetupResult>(`/hosts/${hostId}/proxy/managed`, { method: 'PUT', body: request }),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: proxyKey(hostId) }),
  })
}
