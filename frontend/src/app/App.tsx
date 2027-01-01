import { WifiOff } from 'lucide-react'
import { BrowserRouter, Navigate, Route, Routes, useMatch, useParams } from 'react-router-dom'
import { EnvironmentDashboard, EnvironmentsOverview } from '../features/hosts/index.ts'
import { AccountPage } from '../features/account/index.ts'
import { AiSettingsPage, AuditLogPage, BackupSettingsPage, GitCredentialsSettingsPage, OidcSettingsPage, RegistriesSettingsPage, RetentionSettingsPage, SharedChatSessionsPage, TeamsSettingsPage, UsersSettingsPage, WebhooksSettingsPage } from '../features/settings/index.ts'
import { ChatPage } from '../features/ai-chat/index.ts'
import { ContainersPage, ContainerLogsPage, ContainerConsolePage, ContainerDetailsPage, useConsoleRouteAccess } from '../features/containers/index.ts'
import { ImagesPage } from '../features/images/index.ts'
import { NetworksPage } from '../features/networks/index.ts'
import { DomainsPage } from '../features/domains/index.ts'
import { VulnerabilitiesPage } from '../features/vulnerabilities/index.ts'
import { VolumesPage } from '../features/volumes/index.ts'
import { DeploymentDetailPage, DeploymentsPage } from '../features/deployments/index.ts'
import { NotificationsPage } from '../features/notifications/index.ts'
import { CURRENT_USER_KEY, LoginPage, SetupPage, useCurrentUser, useLogout } from '../features/auth/index.ts'
import { discardOidcError } from '../features/auth/oidcError.ts'
import { AppShell } from './layout/AppShell.tsx'
import { NotAllowedPage } from './layout/PlaceholderPages.tsx'
import { useHostEvents } from '../shared/realtime/useHostEvents.ts'
import { Providers } from './providers.tsx'
import { Fragment, useEffect, useLayoutEffect, type ReactNode } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { applyLanguage, resolveLanguage } from '../shared/i18n/index.ts'
import { ApiError } from '../shared/api/client.ts'
import { Button } from '../shared/ui/index.ts'
import './LoadFailedPage.css'
import './SignOutFailedNotice.css'

/** Subscribes to docker events of the environment in the URL; leaving `/environments/:id/*` unsubscribes. */
function HostEventsBridge() {
  useHostEvents(useMatch('/environments/:id/*')?.params.id)
  return null
}

/** Old `/environments/:id/stacks[/:deploymentId]` URLs forward to `/deployments`. */
function LegacyStacksRedirect() {
  const { id, deploymentId } = useParams()
  return <Navigate to={`/environments/${id}/deployments${deploymentId ? `/${deploymentId}` : ''}`} replace />
}

/** Console page for ADMIN and, while operator exec is enabled, an OPERATOR with OPERATE on the host or the container's deployment; the server still re-checks. */
function ConsoleRoute() {
  const { id: hostId = '', cid = '' } = useParams()
  const { allowed, pending } = useConsoleRouteAccess(hostId, cid)
  if (pending) return <div aria-busy="true" />
  return allowed ? <ContainerConsolePage /> : <NotAllowedPage />
}

function isSetupRequired(error: unknown) {
  return error instanceof ApiError && error.status === 403 && error.code === 'SETUP_REQUIRED' && !error.path?.startsWith('/auth/')
}

/**
 * The server answers every call of a user with a pending setup step (e.g. 2FA switched on for admins) with 403
 * SETUP_REQUIRED. /auth/me is cached forever, so refetch it: AuthGate then shows the setup page. /auth/* answers
 * are ignored to avoid a loop.
 */
function SetupRequiredWatcher() {
  const queryClient = useQueryClient()
  useEffect(() => {
    const refresh = () => void queryClient.invalidateQueries({ queryKey: CURRENT_USER_KEY })
    const unsubscribeQueries = queryClient.getQueryCache().subscribe((event) => {
      if (event.type === 'updated' && event.action.type === 'error' && isSetupRequired(event.action.error)) refresh()
    })
    const unsubscribeMutations = queryClient.getMutationCache().subscribe((event) => {
      if (event.type === 'updated' && event.action.type === 'error' && isSetupRequired(event.action.error)) refresh()
    })
    return () => {
      unsubscribeQueries()
      unsubscribeMutations()
    }
  }, [queryClient])
  return null
}

/** Shown when the first load of the current user fails (server restarting, network down). Try again refetches it. */
function LoadFailedPage({ onRetry, retrying }: { onRetry: () => void; retrying: boolean }) {
  const { t } = useTranslation('app')
  // The live region covers only the text: a retry must not re-announce the button.
  return (
    <div className="load-failed">
      <div className="load-failed__body">
        <span className="load-failed__icon">
          <WifiOff size={20} strokeWidth={1.75} aria-hidden="true" />
        </span>
        <div role="alert">
          <p className="load-failed__title">{t('App.couldNotReachTheServer')}</p>
          <p className="load-failed__desc">{t('App.couldNotReachTheServerDescription')}</p>
        </div>
        <div className="load-failed__action">
          <Button variant="primary" loading={retrying} onClick={onRetry}>
            {t('App.tryAgain')}
          </Button>
        </div>
      </div>
    </div>
  )
}

/** Shown when signing out fails: the session is still open, so say so and offer a retry. */
function SignOutFailedNotice({ onRetry, onDismiss, retrying }: { onRetry: () => void; onDismiss: () => void; retrying: boolean }) {
  const { t } = useTranslation('app')
  return (
    <div className="signout-failed">
      <p className="signout-failed__text" role="alert">
        {t('App.signOutFailed')}
      </p>
      <Button variant="primary" size="sm" loading={retrying} onClick={onRetry}>
        {t('App.tryAgain')}
      </Button>
      <Button size="sm" onClick={onDismiss}>
        {t('App.dismiss')}
      </Button>
    </div>
  )
}

function AuthGate() {
  const { data: user, isPending, isError, refetch, isFetching } = useCurrentUser()
  const logout = useLogout()
  // The user's language (or the browser's while none is chosen) applies before the first paint. Without a
  // session (login, reset, setup, after logout) it is the browser language, never the previous user's.
  const locale = user?.locale
  // A failed background refetch keeps the cached user: the error page is only for a failed first load.
  const loadFailed = isError && user === undefined
  const settled = !isPending && !loadFailed
  useLayoutEffect(() => {
    if (settled) applyLanguage(resolveLanguage(locale))
  }, [settled, locale])

  // A failed single sign-on is only worth showing until someone is signed in.
  const signedIn = Boolean(user)
  useEffect(() => {
    if (signedIn) discardOidcError()
  }, [signedIn])

  if (isPending) return <div aria-busy="true" />
  if (loadFailed) return <LoadFailedPage onRetry={() => void refetch()} retrying={isFetching} />
  if (user === null) return <LoginPage />
  // setupStep is authoritative; older responses only carry setupRequired (= password step).
  const setupStep = user.setupStep ?? (user.setupRequired ? 'PASSWORD' : null)
  if (setupStep) return <SetupPage username={user.username} step={setupStep} />

  const isAdmin = user.role === 'ADMIN'

  return (
    <AppShell user={user} onSignOut={() => logout.mutate()} signingOut={logout.isPending}>
      <HostEventsBridge />
      {logout.isError && <SignOutFailedNotice onRetry={() => logout.mutate()} onDismiss={() => logout.reset()} retrying={logout.isPending} />}
      <Routes>
        <Route path="/" element={<EnvironmentsOverview role={user.role} />} />
        <Route path="/environments/:id" element={<EnvironmentDashboard />} />
        {/* One line per resource: later tasks swap the placeholder for the real list page. */}
        <Route path="/environments/:id/deployments" element={<DeploymentsPage />} />
        <Route path="/environments/:id/deployments/:deploymentId" element={<DeploymentDetailPage />} />
        {/* Bookmarks from before the stack -> deployment rename. */}
        <Route path="/environments/:id/stacks" element={<LegacyStacksRedirect />} />
        <Route path="/environments/:id/stacks/:deploymentId" element={<LegacyStacksRedirect />} />
        <Route path="/environments/:id/containers" element={<ContainersPage />} />
        <Route path="/environments/:id/containers/:cid" element={<ContainerDetailsPage />} />
        <Route path="/environments/:id/containers/:cid/logs" element={<ContainerLogsPage />} />
        <Route path="/environments/:id/containers/:cid/console" element={<ConsoleRoute />} />
        <Route path="/environments/:id/images" element={<ImagesPage />} />
        <Route path="/environments/:id/networks" element={<NetworksPage />} />
        <Route path="/environments/:id/volumes" element={<VolumesPage />} />
        <Route path="/environments/:id/domains" element={<DomainsPage />} />
        <Route path="/environments/:id/vulnerabilities" element={<VulnerabilitiesPage />} />
        <Route path="/assistant" element={<ChatPage role={user.role} />} />
        <Route path="/assistant/:sessionId" element={<ChatPage role={user.role} />} />
        <Route path="/notifications" element={<NotificationsPage />} />
        <Route path="/account" element={<AccountPage user={user} />} />
        <Route path="/settings/notifications" element={isAdmin ? <WebhooksSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/retention" element={isAdmin ? <RetentionSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/users" element={isAdmin ? <UsersSettingsPage currentUsername={user.username} /> : <NotAllowedPage />} />
        <Route path="/settings/teams" element={isAdmin ? <TeamsSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/git" element={isAdmin ? <GitCredentialsSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/registries" element={isAdmin ? <RegistriesSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/oidc" element={isAdmin ? <OidcSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/ai" element={isAdmin ? <AiSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/ai/shared" element={isAdmin ? <SharedChatSessionsPage /> : <NotAllowedPage />} />
        <Route path="/settings/audit-log" element={isAdmin ? <AuditLogPage /> : <NotAllowedPage />} />
        <Route path="/settings/backup" element={isAdmin ? <BackupSettingsPage /> : <NotAllowedPage />} />
        <Route path="/settings/*" element={<NotAllowedPage />} />
        <Route path="*" element={<EnvironmentsOverview role={user.role} />} />
      </Routes>
    </AppShell>
  )
}

/**
 * Remounts the app tree when the language changes. Texts read through `i18n.t` in memoised column definitions
 * and chart builders would otherwise keep the old language, and a remount is the one approach that cannot
 * miss a spot. Server state lives in the QueryClient above, so nothing is refetched. The Account page
 * gives the focus back to its language select.
 */
function LanguageBoundary({ children }: { children: ReactNode }) {
  const { i18n } = useTranslation()
  return <Fragment key={i18n.language}>{children}</Fragment>
}

export function App() {
  return (
    <Providers>
      <BrowserRouter>
        <SetupRequiredWatcher />
        <LanguageBoundary>
          <AuthGate />
        </LanguageBoundary>
      </BrowserRouter>
    </Providers>
  )
}
