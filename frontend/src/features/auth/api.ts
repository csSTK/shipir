import {
  type QueryClient,
  useMutation,
  useQuery,
  useQueryClient,
} from "@tanstack/react-query";
import { ApiError, apiFetch } from "../../shared/api/client.ts";
import { applyLanguage, resolveLanguage } from "../../shared/i18n/index.ts";

export type SetupStep = "PASSWORD" | "TWO_FACTOR" | "ENVIRONMENT";

export interface CurrentUser {
  username: string;
  role: "ADMIN" | "OPERATOR" | "VIEWER";
  setupRequired: boolean;
  /** Which first-start step is pending; `null` once setup is complete. */
  setupStep?: SetupStep | null;
  twoFactorEnabled?: boolean;
  /** Issuer of the linked single sign-on identity; null/absent for local accounts. */
  externalIssuer?: string | null;
  /** Chosen UI language (`en`/`de`); null/absent while none is chosen (the browser language applies). */
  locale?: string | null;
}

/** Login answer for a user with 2FA: no session yet, a code is needed. */
export interface MfaRequired {
  mfaRequired: true;
}

export function isMfaRequired(
  result: CurrentUser | MfaRequired | undefined,
): result is MfaRequired {
  return !!result && "mfaRequired" in result;
}

export interface LoginRequest {
  username: string;
  password: string;
}

export const CURRENT_USER_KEY = ["auth", "me"] as const;

/**
 * Removes every cached query except the current-user one, so a new sign-in never shows the previous user's data.
 * `clear()` would also drop the observed current-user query and detach AuthGate from it.
 */
function dropCachedData(queryClient: QueryClient) {
  queryClient.removeQueries({
    predicate: (query) =>
      query.queryKey[0] !== CURRENT_USER_KEY[0] ||
      query.queryKey[1] !== CURRENT_USER_KEY[1],
  });
}

/**
 * Resolves to the session user, or `null` when not signed in (401). The session cookie is shared by all tabs of
 * the browser, so another tab may sign out or sign in as someone else: the answer is refetched whenever the
 * window gets focus back. If it names another user than the one on screen (or none any more), the cached data
 * of the previous user is dropped, like on a sign-in in this tab.
 */
export function useCurrentUser() {
  const queryClient = useQueryClient();
  return useQuery({
    queryKey: CURRENT_USER_KEY,
    queryFn: async () => {
      const previous = queryClient.getQueryData<CurrentUser | null>(CURRENT_USER_KEY);
      let current: CurrentUser | null;
      try {
        current = (await apiFetch<CurrentUser>("/auth/me")) ?? null;
      } catch (error) {
        if (error instanceof ApiError && error.status === 401) current = null;
        else throw error;
      }
      if (previous !== undefined && previous?.username !== current?.username) dropCachedData(queryClient);
      return current;
    },
    retry: false,
    staleTime: Infinity,
    refetchOnWindowFocus: "always",
  });
}

/** Stores the user's UI language (null = follow the browser) and switches the UI once the server has it. */
export function useChangeLocale() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (locale: string | null) =>
      apiFetch<void>("/auth/me/locale", { method: "PUT", body: { locale } }),
    onSuccess: (_, locale) => {
      applyLanguage(resolveLanguage(locale));
      queryClient.setQueryData<CurrentUser | null>(CURRENT_USER_KEY, (user) =>
        user ? { ...user, locale } : user,
      );
    },
  });
}

export function useLogin() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: LoginRequest) =>
      apiFetch<CurrentUser | MfaRequired>("/auth/login", {
        method: "POST",
        body: request,
      }),
    // With 2FA there is no session yet: the second step finishes the sign-in.
    onSuccess: (result) => {
      if (isMfaRequired(result)) return;
      // Drop whatever the previous user on this tab had cached before the new user is set.
      dropCachedData(queryClient);
      queryClient.setQueryData(CURRENT_USER_KEY, result);
    },
  });
}

/** Second sign-in step: TOTP code (6 digits) or recovery code (XXXXX-XXXXX). */
export function useVerifyTwoFactor() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (code: string) =>
      apiFetch<CurrentUser>("/auth/2fa/verify", {
        method: "POST",
        body: { code },
      }),
    onSuccess: (user) => {
      dropCachedData(queryClient);
      queryClient.setQueryData(CURRENT_USER_KEY, user);
    },
  });
}

export interface TwoFactorSetup {
  secret: string;
  otpauthUri: string;
}

/**
 * Starts enrolment; the secret lives only in the caller's state until confirmed. `gcTime: 0` evicts the settled
 * mutation from the cache as soon as nothing observes it, so the secret is not kept in memory.
 */
export function useTwoFactorSetup() {
  return useMutation({
    mutationFn: () =>
      apiFetch<TwoFactorSetup>("/auth/2fa/setup", { method: "POST" }),
    gcTime: 0,
  });
}

/** `gcTime: 0` for the same reason as `useTwoFactorSetup`: the recovery codes are not kept in the cache. */
export function useConfirmTwoFactor() {
  return useMutation({
    mutationFn: (code: string) =>
      apiFetch<{ recoveryCodes: string[] }>("/auth/2fa/confirm", {
        method: "POST",
        body: { code },
      }),
    gcTime: 0,
  });
}

export function useDisableTwoFactor() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: { password: string; code: string }) =>
      apiFetch<void>("/auth/2fa/disable", { method: "POST", body: request }),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: CURRENT_USER_KEY });
    },
  });
}

export function useLogout() {
  const queryClient = useQueryClient();
  return useMutation({
    // A 401 means the session is already gone: that is a sign-out too, not a failure.
    mutationFn: () =>
      apiFetch<void>("/auth/logout", { method: "POST" }).catch((error: unknown) => {
        if (!(error instanceof ApiError && error.status === 401)) throw error;
      }),
    onSuccess: () => {
      queryClient.clear();
      queryClient.setQueryData(CURRENT_USER_KEY, null);
    },
  });
}

export interface ChangePasswordRequest {
  currentPassword: string;
  newPassword: string;
}

/** Replaces the initial password; on success `/auth/me` is refetched so the gate drops the setup step. */
export function useChangePassword() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: ChangePasswordRequest) =>
      apiFetch<void>("/auth/password", { method: "POST", body: request }),
    // Not awaited: the mutation reports success right away, the gate swaps pages once /me refetched.
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: CURRENT_USER_KEY });
    },
  });
}

/** Always 202 for any username, so the response never reveals whether the account exists. */
export function useRequestPasswordReset() {
  return useMutation({
    mutationFn: (request: { username: string }) =>
      apiFetch<void>("/auth/password-reset/request", {
        method: "POST",
        body: request,
      }),
  });
}

export interface ConfirmPasswordResetRequest {
  username: string;
  code: string;
  newPassword: string;
}

/** 204 on success; 400 INVALID_RESET_CODE or PASSWORD_POLICY otherwise. */
export function useConfirmPasswordReset() {
  return useMutation({
    mutationFn: (request: ConfirmPasswordResetRequest) =>
      apiFetch<void>("/auth/password-reset/confirm", {
        method: "POST",
        body: request,
      }),
  });
}

export interface OidcPublicConfig {
  enabled: boolean;
  /** Provider host shown on the button; null while single sign-on is off. */
  displayName: string | null;
  localLoginEnabled: boolean;
}

const OIDC_DEFAULT: OidcPublicConfig = {
  enabled: false,
  displayName: null,
  localLoginEnabled: true,
};

/** Public. Any failure falls back to plain local login so the login page never breaks. */
export function useOidcConfig() {
  return useQuery({
    queryKey: ["auth", "oidc-config"],
    queryFn: async () => {
      try {
        return (
          (await apiFetch<OidcPublicConfig>("/auth/oidc/config")) ??
          OIDC_DEFAULT
        );
      } catch {
        return OIDC_DEFAULT;
      }
    },
    retry: false,
  });
}

/**
 * Public. Whether self-service reset works (the server has a mailer). Only an explicit `false` hides it:
 * if the answer is unknown, the reset page still shows the same message on a 404.
 */
export function usePasswordResetAvailable() {
  return useQuery({
    queryKey: ["auth", "password-reset-available"],
    queryFn: async () => {
      try {
        const body = await apiFetch<{ available: boolean }>("/auth/password-reset");
        return body?.available !== false;
      } catch {
        return true;
      }
    },
    retry: false,
  });
}
