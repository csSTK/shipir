# Shipir

A web platform for managing Docker containers and Compose stacks. Think of it as a simplified Portainer, built so non-experts can use it: forms instead of mandatory YAML, with a raw editor for those who want one.

> **Status:** in active development. The features listed below are implemented; the latest tagged release is `v0.1.0`.
>
> **Not production-hardened:** this is a learning and portfolio project without an external security audit. Run it only on hosts and networks you control. Known security findings and how to report new ones: [SECURITY.md](SECURITY.md). Licensed under [MIT](LICENSE).

## Screenshots

<p align="center">
  <img src="docs/images/environments-overview.png" alt="Environments overview with one Docker environment named Local, showing its status, Docker version, CPU, memory and container counts" width="48%">
  <img src="docs/images/deployment-wizard.png" alt="Add deployment dialog in form wizard mode, with two services (web and db), a shared network and an environment variable taken from a deployment variable" width="48%">
  <img src="docs/images/container-logs.png" alt="Live container log of the demo-web container, with a stderr line highlighted in red" width="48%">
  <img src="docs/images/ai-chat.png" alt="AI assistant chat that proposes deploying demo-web and waits for the user to confirm or reject the action" width="48%">
</p>

<p align="center">
  <img src="docs/images/deploy-flow.gif" alt="Animated deploy flow: a new deployment named shop is created from a Compose file, Deploy is clicked, the live output lists the pulled image, network and containers being started, and the badge changes to Succeeded" width="80%">
</p>

## Why this project

This is a learning project. The priorities are clean architecture, meaningful tests and well-reasoned decisions over feature count.

## Features

- **Containers:** list, start, stop, restart, pause and kill, inspect (a details page with image, command, mounts, ports, networks and health check; env values are masked for viewers) and view stats, across one or more Docker hosts. Edit (recreated, with rollback if it fails), duplicate and change resource limits. Users with operate access create single containers, networks and volumes with forms.
- **Container files:** ADMINs browse, download and upload files inside a running container through the Docker archive API. Every transfer is audited and size-limited.
- **Volumes:** download a volume as a `.tar` backup, restore an archive into a volume (overlays existing files; in-use volumes need an explicit confirm; 100 MB limit, its own property `shipir.volume-backup.max-bytes`; the multipart limits must stay at least as large) and schedule recurring backups with retention (stored under `shipir.volume-backup.dir`, `SHIPIR_VOLUME_BACKUP_DIR`; `docker-compose.yml` mounts the named volume `shipir-volume-backups` at `/data/volume-backups`).
- **Image build, tag and push:** admins can build an image from an uploaded `.tar`/`.tar.gz` context or a Git repository (Dockerfile path, build args, no-cache, live output); build runs the Dockerfile on the Docker daemon, which is why it is admin only. Admins and operators can tag an image and push it to a registry (stored registry logins are used). Limits: `shipir.images.max-build-context` (default 200 MB, so the multipart upload limit is 201 MB) and `shipir.images.build-timeout` (30 min). Build args are visible in the image history: never put secrets in them.
- **Disk usage:** the environment dashboard shows how much disk Docker uses (images, containers, volumes, build cache) and what could be reclaimed, with the ten largest items and a link to the cleanup dialog. Needs access to the whole environment.
- **Environments (Docker hosts):** manage multiple Docker hosts (local Unix socket or remote TCP with TLS), with health checks. Environments can be tagged, and the overview can be filtered by tag. Each environment has a dashboard and resource pages for its deployments, containers, images, networks and volumes.
- **Deployments (Compose projects):**
  - Create deployments from a bundled app template (nginx, postgres, wordpress, vaultwarden, gitea, grafana, jellyfin, home-assistant, nextcloud, ...), with a form wizard that generates the YAML, or write it yourself in an advanced editor with schema validation. About 33 templates ship with pinned image tags. Install on a card opens a small dialog prefilled with a free name, free host ports, default values and randomly generated passwords; one confirm creates and deploys the app (OPERATOR/ADMIN). Customize opens the wizard instead. Host ports already taken on the target host are replaced, and you can edit them.
  - **Import from Portainer:** admins and operators can import a stack from a `docker-compose.yml` (+ optional `stack.env`/`.env`) picked from disk, read only in the browser, or straight from a Portainer instance (URL + API access token; standalone Compose stacks only). Simple stacks open in the form wizard, others in the YAML editor with a hint why. The Portainer token is used per request only, never stored, logged or audited; a Portainer on a private network needs `shipir.egress.allow-private-ranges`, and its TLS certificate must be trusted (Portainer's default HTTPS on 9443 is self-signed, which fails with a certificate hint: use a CA-signed certificate or add the CA to the server's trust store). Answers over 1 MiB (very many stacks or env variables) are refused with an explanation; use the file upload then.
  - Deploy, stop and pull, with live output. A deploy, Git redeploy or rollback to an earlier version rebuilds the images of services with `build:` whose sources are there; if a build fails, no container is touched.
  - **Domains and HTTPS:** a service in the wizard can get a domain. Shipir detects a running Traefik or caddy-docker-proxy on the host and generates the proxy labels and network (Traefik routers expect an entrypoint `websecure` and a resolver `letsencrypt`). Without a proxy, the wizard offers a bundled Traefik template (needs an ADMIN to deploy, as it mounts the Docker socket).
  - Every deploy is versioned, so you can see history and roll back. Before a rollback or a deploy of changed files, a diff of the Compose YAML and the `.env` keys shows what changes; values stay hidden.
  - Environment variables per deployment, stored encrypted.
  - Deployments from a (private) Git repository with an access token: Pull & redeploy, and optional polling that redeploys on new commits.
  - Optional automatic image updates for deployments from a file: when a newer image exists, Shipir pulls and restarts inside a daily UTC time window, waits for the containers to be healthy and rolls back to the previous image digests if they are not. Notifications: image update applied or failed.
- **Domains (managed reverse proxy):** the Domains page of an environment sets up and runs a Traefik or Caddy reverse proxy as its own deployment and publishes containers under a domain with HTTPS. An ADMIN sets the proxy up (ports 80 and 443 must be free on the host); OPERATORs publish, change and unpublish routes; VIEWERs only read. Certificate modes: Let's Encrypt with the HTTP challenge, the DNS challenge (Traefik only; needs a DNS provider and its credentials on the proxy), an internal CA and your own uploaded certificate. The proxy configuration reaches the container through a named volume, so Traefik needs no Docker socket. DNS credentials and uploaded certificate keys are stored encrypted and need `SHIPIR_ENCRYPTION_KEY`. Advanced mode (switch on the page) adds aliases, path prefix, backend protocol, entrypoint, basic auth, response headers, proxy settings and a raw custom configuration file with validation and version history (for Traefik, the running proxy's own Traefik loads the file as a test first, so one it cannot load is refused). An ADMIN can remove the proxy on the page, including when its deployment is already gone. Containers in network mode `host` or `none` cannot be published. The proxy deployment is system-managed: only ADMINs can see its configuration and env, change, stop or remove it, open consoles into it, or back up its volumes; others see it as "managed via Domains". A route follows the container Shipir knows: it is bound to the container id and the owning deployment when published, and Shipir rebinds it after its own recreates (a Compose run of that deployment, a container recreate). Only ADMINs may join the network `shipir-proxy` from a Compose file or `network_mode`; for everyone else the deployment is refused (also an existing one at its next deploy) with the advice to remove the network and publish the container on the Domains page, which attaches it for you. A different container that merely takes the name is not attached to the proxy network and not published; the route is shown as "Detached" and stays so until it is published again or the container is back. Deleting an environment leaves the proxy (container, volumes, network `shipir-proxy`) on the Docker host unless you tick "Also remove the managed proxy" in the delete dialog (shown only when the environment has one, off by default). Then Shipir runs the proxy removal first (compose down, both volumes, the network if no container uses it); if the host is unreachable or something fails, the environment is still deleted and the dialog lists what is left on the Docker host so you can remove it by hand. Deleting an environment always removes its data on the Shipir server too: the deployment directories (including the decrypted `.env` and Git checkouts) and the stored volume backups; links inside are removed, never followed, and a directory that could not be removed is listed in the dialog as well.
- **Config editor:** edit a deployment's config files in the browser, with protection against path traversal and an automatic backup before every write. Right after deleting a file you can bring it back with Undo. Files that usually hold secrets (`.env*`, `*.env`, anything with `secret` in its path, `*.pem`, `*.key`; also inside the Git checkout) are visible in the file tree but their content can only be read with operate access: viewers (and users with a view-only grant) get 403. The AI assistant never reads files or environment variable values for any role.
- **Vulnerability scanning:** an ADMIN can switch scanning on per environment (off by default). Shipir then scans the image of every running container for known CVEs with [Trivy](https://trivy.dev/) once a day (`shipir.vulnerability.cron`, default 03:30 server time) and on demand with Scan now (ADMIN, or an OPERATOR with OPERATE on the environment; answers 202, 409 `SCAN_RUNNING` while a scan of that environment runs, 409 `SCAN_DISABLED` when it is off, 429 `SCAN_COOLDOWN` with a `Retry-After` header for `shipir.vulnerability.scan-now-cooldown`, default 5m, after a finished Scan now of that environment; it applies to every role including ADMIN, not to the daily scan, is kept in memory so a restart clears it, and `0s` turns it off; a run that scanned nothing does not start it). An image ID is scanned once per run even when several containers or environments use it, and its scan is deleted when no running container has used it for `shipir.vulnerability.unused-retention` (default 30d): the daily run refreshes "last seen" for the images it finds on enabled hosts, so scans of images not seen for that long are purged, also after scanning was turned off for the host. While scanning is off, the API returns no containers or findings for the host. `GET /api/hosts/{id}/vulnerabilities` and `.../summary` return, per running container, the scan status (`OK`, `FAILED` with an error code, or `NOT_SCANNED`; a failed scan is never shown as zero findings), the severity counts and the findings with fix advice. Visibility follows the host and deployment grants, and the managed proxy is ADMIN-only. **Security and cost:** the scanner is a one-shot `aquasec/trivy` container (pinned by digest, `shipir.vulnerability.scanner-image`) that mounts the host's Docker socket read-only. A socket mount is root-equivalent on that host, so enable it only for hosts you trust Shipir to run it on. Each enabled host downloads the Trivy image and the vulnerability database (several hundred MB, refreshed by Trivy) from the internet and keeps the database in the named volume `shipir-trivy-cache`, so allow that egress and plan the disk space. That volume stays on the Docker host when scanning is turned off or the environment is deleted in Shipir; remove it by hand if you do not want it (`docker volume rm shipir-trivy-cache`).
- **Logs:** container logs with search and highlighting, a stderr-only filter and a download button (`.../logs/download`, capped by `shipir.log-download.max-bytes`, at most `shipir.log-download.max-per-user` downloads at once). A deployment's detail page also shows the combined live log of all its containers with a colour per service.
- **Uptime checks:** admins and operators can add HTTP(S) checks to a deployment (up to 10, every 30 s to 24 h, expected status, timeout). A check goes DOWN after 2 consecutive failures (`shipir.uptime.failure-threshold`) and UP again after one success; both changes create a notification (and webhook event) without the URL. Results are kept 14 days (`shipir.uptime.result-retention`). Targets go through the outbound-request protection below: checks against LAN or loopback addresses need `SHIPIR_EGRESS_ALLOW_PRIVATE_RANGES=true`, otherwise the check reports `EGRESS_DENIED` in the UI (notifications and webhooks show it as `CONNECTION_FAILED`).
- **Compose profiles and per-service actions:** admins and operators pick the active Compose profiles of a deployment and, in the Services card on the deployment page, restart, pull or bring up a single service, or start the whole deployment again without a redeploy. Profiles apply to every run of that deployment, and the host-level settings check also covers services behind a profile.
- **Usage history:** Shipir records CPU, memory, network and disk I/O of every running container once a minute (`shipir.stats.interval`) and shows history charts (1 hour to 30 days) on the container page and, summed up, on the environment dashboard. Samples are kept for the `stats_days` retention (default 7 days, set via the retention API) and purged daily.
- **Live streaming:** container logs, container stats (CPU, memory, network, disk I/O with sparklines), Docker events, Compose output and an exec terminal over WebSocket. The exec terminal is ADMIN only by default. OPERATORs can open consoles only if `shipir.streaming.exec.operator-enabled` is `true` (env `SHIPIR_STREAMING_EXEC_OPERATOR_ENABLED`, default `false`, passed through `docker-compose.yml`), and then only with an OPERATE grant on the host or the owning deployment. A user can have up to 24 WebSocket connections open at once. Consoles are session-only (never via API tokens) and every console is audited with the role.
- **Users and access control:** admins create, edit, disable and delete users. Users have roles (Admin, Operator, Viewer) plus fine-grained permissions per host and deployment, which can also be granted to teams (Settings > Teams); a user gets the best level of their own and their teams' grants. An OPERATE grant on a deployment also allows starting, stopping and restarting that deployment's containers; other container changes still need OPERATE on the host. Usernames are case-insensitive (`Admin` and `admin` are the same user); on upgrade, existing names that differ only by case are renamed to `name (id prefix)` for all but the oldest account.
- **Registry credentials:** admins store logins for private registries (ghcr.io, Docker Hub, GitLab, self-hosted), and deployments use them when Compose pulls images.
- **API documentation:** an OpenAPI spec and Swagger UI at `/api/docs`, for signed-in users.
- **API tokens and webhooks:** every user can create personal API tokens (Account) and call the API with `Authorization: Bearer shp_...`; a token acts with its owner's permissions but never with ADMIN power (the role is capped at OPERATOR: no user management, backup, settings, container exec or host-level Compose features, no WebSocket), is shown once and only stored hashed. At most `shipir.api-tokens.max-per-user` (20) tokens per user; changing or resetting the password revokes all of the user's tokens; the AI chat endpoints are session-only; `/api/auth/me` reports the effective (capped) role; repeated invalid bearer credentials lock the client address for a while (further invalid credentials get 429, valid tokens still work; audited as `LOGIN_THROTTLED`). Each deployment can have a redeploy webhook (`POST /api/webhooks/deploy/<secret>`) that pulls the new images or Git changes, for CI pipelines. Creating a token (and the ADMIN backup download under Settings > Backup) asks you to confirm it's you again: the current password plus a code if two-factor is on, or, for single sign-on users, a fresh sign-in at the provider (`prompt=login`; the provider's `auth_time` may be at most `shipir.security.step-up.sso-max-age`, default `5m`, old). Wrong answers count like login attempts and lock out after repeated failures.
- **Audit log and retention:** a record of who did what, and when. Retention settings control how long audit entries, notifications, AI chat sessions and usage samples are kept; a daily job purges what has expired.
- **Notifications:** in-app and webhook notifications for host up and down, failed deployments, crashed or unhealthy containers, failed Git or image auto-updates, applied or failed image updates, and uptime checks going down or up. Each user can switch individual notification types off for the in-app feed (all are on by default), and each webhook lists the event types it receives. Webhook URLs are stored encrypted.
- **Search:** Cmd/Ctrl+K opens a command palette that finds the environments, deployments and containers you can see, and jumps to any page.
- **Languages:** the UI is available in English and German. Every user picks the language under Account; without a choice it follows the browser language. Backend errors stay English codes and the frontend translates them.
- **AI assistant:** an in-app chat (any OpenAI-compatible API, NVIDIA build by default, or native Google Gemini; an admin picks the provider and sets its key at Settings > AI assistant) that answers from live data and acts as the signed-in user with their role. A floating assistant button on every page opens the chat with the current page as context. Every change waits for an explicit Confirm. Chats are saved, can be reopened, and can be shared read-only with admins for debugging.

**AI assistant: data sent to the provider and limits.** The assistant calls a third-party model (your configured provider) and sends it, on every model call: the system prompt, the newest part of the chat (default: last 40 messages or about 60000 characters; older messages are dropped), your messages, and the results of the read tools you could use yourself (host, container, image, network, volume and deployment data, Compose YAML and deployment versions, notifications, Git credential names, and for ADMINs the audit log). Variable values (`env`), passwords, tokens, private keys and the Git credential secrets are never put into tool results or the history. Tool results are sent wrapped in `<tool_data>` and the model is told to treat them as untrusted data, because names, files and notifications can be written by other users or images; a write still never runs without your Confirm, and the Confirm card shows every argument and warns when the proposal followed tool content. Do not use a provider you do not trust with your infrastructure data. Limits per user (properties under `shipir.ai.chat.*`): `messages-per-minute` (default 20, then 429 `RATE_LIMITED`), `max-concurrent-runs` (default 3, then 429 `TOO_MANY_RUNS`), `max-history-messages` (40), `max-history-chars` (60000), `max-iterations` (8 model calls per run).

## Upgrade notes

- **Permissions (shipr-cbw):** OPERATOR and VIEWER users only see the environments and deployments an ADMIN grants them (Settings > Users > Access). After upgrading, existing non-admin users see nothing until they are granted access.

- **Case-insensitive usernames (V44, shipr-kqbc.29):** usernames are now unique ignoring case. If two existing users differed only by case, the migration kept the oldest one and renamed the others to `name (id8)` (first 8 characters of the user id); those users can no longer sign in with their old spelling. After upgrading, check Settings > Users for names ending in `(xxxxxxxx)` and tell the affected people their new username (or rename them). The username `system` (any case) is reserved for background jobs in the audit log and cannot be created.
- **Managed proxy image:** an existing managed Traefik or Caddy proxy gets its pinned image when its deployment is next deployed or started (restarting only its container is not enough). Until then, ADMINs see a notice on the Domains page that the proxy may be behind its stored configuration; deploy the proxy again to clear it.
- **Git deployments:** Git data now lives in `.git-store` under the stacks directory, outside the checkout, which no longer contains a `.git` directory. After updating, the first start, deploy or rollback of an existing Git deployment fetches its commit again, so the Git server must be reachable and the stored credential must still work. Versions from before the update can only be rolled back to if the server still provides their commit. Builds and scripts that run `git` inside the checkout no longer work. A repository close to `shipir.git.max-checkout-size` (500 MB by default) may need a higher limit.
- **Server folders in deployments (OPERATOR):** a deployment that bind-mounts a folder or file of the server (also a relative `./data`) can only be saved or deployed by an ADMIN. An OPERATOR whose deployment has such a mount must stop the deployment first (this removes its containers), remove the mount from the compose file and save, or ask an ADMIN to do it.
- **Services with `image:` and `build:`:** every deploy now builds them when their build folder and Dockerfile are on the server; before, an existing image was used. Without the sources Shipir still pulls the image.
- **Stop and Delete:** both now remove all containers of the deployment's Compose project, also those of inactive profiles and of services no longer in the file.
- **Leftover files:** a new deployment is refused if the server still has files under its name, for example from a delete that could not finish in an earlier version. An admin has to remove that folder (or its Git data in `.git-store`) in the stacks directory, or you choose another name.
- **Names of unmanaged projects:** a new deployment is also refused if containers of a Compose project with that name already run or exist on the environment; adopt that project or choose another name. A draft that was never deployed under such a name cannot be deployed or stopped; deleting it leaves the containers alone.
- **Build settings:** the backend image now includes buildx, so Dockerfiles and `build:` sections that need BuildKit work. For users who are not ADMIN some build settings are stricter: `build.cache_to` is not accepted and `build.cache_from` must be an image reference; `${...}` and `%{...}` are not accepted in build settings (`${...}` still works in argument values and in `dockerfile_inline`; move a `%{...}`, for example from `curl -w '%{http_code}'`, from `dockerfile_inline` to a Dockerfile); build secrets cannot use reserved names such as `DOCKER_*`, `BUILDX_*` or `HOME`; and a `<Dockerfile>.rego` file next to the Dockerfile is not accepted. An existing deployment that uses one of these is refused at its next save or deploy until it is changed or an ADMIN does it.

## Tech stack

| Area | Choice |
|---|---|
| Backend | Java (current LTS), Spring Boot |
| Frontend | React, React Query, Monaco Editor |
| Database | PostgreSQL 16 with Flyway migrations |
| Docker access | [docker-java](https://github.com/docker-java/docker-java), wrapped behind the app's own interfaces |
| Compose | The `docker compose` CLI, run as a subprocess |
| Real-time | WebSocket with STOMP |
| Security | Spring Security, role-based access control |
| Testing | JUnit 5, Testcontainers, ArchUnit |

## Architecture

The backend is organized **package-by-feature** (`docker`, `host`, `compose`, `config_editor`, `streaming`, `auth`, `permission`, `audit`) rather than by technical layer. Each feature owns its entities, services, DTOs and controllers.

A few deliberate design choices:

- **Docker access goes through an abstraction.** The rest of the app never sees docker-java types. This keeps the core testable and leaves room for other connection types later, such as a remote agent.
- **Compose isn't reimplemented.** The app stores Compose files and runs the official `docker compose` CLI, streaming its output to the browser.
- **The schema is owned by Flyway**, not Hibernate (`ddl-auto: validate`).
- **Auditing is cross-cutting** and done with AOP, not repeated by hand in every service.
- **Security first.** Access to Docker is effectively root on the host, so all file access is validated against allowed base directories, subprocesses never go through a shell, and secrets are never stored in plain text or logged.

## Out of scope (for now)

- Hosted SaaS with a cloud control plane and customer-side agents
- Provisioning hosts for third parties

## Getting started

### Prerequisites

- **JDK 25** — any OpenJDK 25 distribution, e.g. [Eclipse Temurin](https://adoptium.net/).
- **Maven** — not needed locally; the Maven wrapper (`backend/mvnw`) downloads it on first use.
- **Node.js 24+** — download from [nodejs.org](https://nodejs.org) or `brew install node`.
- **pnpm 9** — run `corepack enable` to install it via corepack, or `npm install -g pnpm@9.14.4`.
- **Docker** — install [Docker Desktop](https://www.docker.com/products/docker-desktop) or Docker Engine. Needed for running containers, and **must be running for the backend tests**: they start a throwaway PostgreSQL 16 via Testcontainers (no local Postgres or `DB_PASSWORD` required).
- **git** — to clone the repository.

### Clone and build

```bash
git clone https://github.com/csSTK/shipir.git
cd shipir
```

### Local database (PostgreSQL 16)

The backend needs a local PostgreSQL. It runs in Docker via `docker-compose.dev.yml`:

```bash
cp .env.example .env                                   # then set DB_PASSWORD in .env (.env is gitignored)
docker compose -f docker-compose.dev.yml up -d         # start PostgreSQL on localhost:5432
docker compose -f docker-compose.dev.yml ps            # wait until the status shows "healthy"
```

The connection is configured with five variables, all listed in `.env.example`:

| Variable | Default | Meaning |
|---|---|---|
| `DB_PASSWORD` | none (required) | Password of the database user. Set it in `.env`, never commit it |
| `DB_HOST` | `localhost` | Host the backend connects to |
| `DB_PORT` | `5432` | Port on the host, also the published port of the container |
| `DB_NAME` | `shipir` | Database name |
| `DB_USER` | `shipir` | Database user |
| `SHIPIR_INITIAL_ADMIN_PASSWORD` | none (required on first start) | Password of the initial `admin` account, created only while the users table is empty; the admin must change it on first login. Ignored afterwards |

The compose file reads `DB_NAME`, `DB_USER` and `DB_PORT` from `.env` as well, so the container and the backend always agree.

**Port clash:** if a native PostgreSQL (e.g. Postgres.app) already listens on `127.0.0.1:5432`, it shadows the Docker database. Set `DB_PORT=5433` in `.env` and restart the container; the backend then needs `DB_PORT=5433` too (see below).

Stop the database with `docker compose -f docker-compose.dev.yml down` (add `-v` only if you want to delete the data).

### Hosting with Docker

`docker-compose.yml` runs the backend and the frontend (nginx, serving the built app and proxying `/api` and `/ws`). PostgreSQL is **not** part of this file: point the app at an existing PostgreSQL 16 server.

```bash
cp .env.example .env                                   # then set DB_PASSWORD and DB_HOST (external database) in .env
docker login ghcr.io                                   # once per host: GitHub user + token with read:packages
docker compose -f docker-compose.yml pull              # pull ghcr.io/csstk/shipir-*:${SHIPIR_TAG:-latest}
docker compose -f docker-compose.yml up -d             # app on http://localhost:${SHIPIR_PORT:-8080}
```

The images on ghcr.io are private, so `docker login ghcr.io` is required before the pull; without it, the pull fails with `unauthorized`. Use a personal access token (classic) with the `read:packages` scope as the password.

Without a pull (or when the images don't exist on ghcr.io yet), `docker compose -f docker-compose.yml build` builds both images locally, and `up` uses them.

Required in `.env`: `DB_PASSWORD`, `DB_HOST` and `DOCKER_GID`. Compose stops with a message if one is missing. On the first start (empty database) also `SHIPIR_INITIAL_ADMIN_PASSWORD`; without it the backend refuses to start. Optional: `DB_PORT`, `DB_NAME`, `DB_USER`, `SHIPIR_TAG` (image tag), `SHIPIR_PORT` (host port, default `8080`), `SHIPIR_ENCRYPTION_KEY`, `SHIPIR_HTTPS`, `SHIPIR_SECURITY_TRUSTED_PROXIES` (see below), `SHIPIR_STREAMING_EXEC_OPERATOR_ENABLED` (default `false`) and `SHIPIR_OIDC_PUBLIC_BASE_URL` (default empty). All of them are listed in `.env.example`.

**First login:** sign in as `admin` with `SHIPIR_INITIAL_ADMIN_PASSWORD`. Shipir then asks for a new password (15–128 characters with upper- and lowercase letters, a digit and a symbol) before anything else is usable. Next, the admin adds the first Docker environment: the local Docker socket, or a remote Docker engine over TCP with TLS client certificates (needs `SHIPIR_ENCRYPTION_KEY`). Shipir tests the connection before saving it. Later logins skip both steps. Every user can enable two-factor authentication (TOTP app plus 10 one-time recovery codes; needs `SHIPIR_ENCRYPTION_KEY`) under Account, and login then asks for the code. Admins can reset a user's 2FA and require it for all admins (Settings > Users); admins without 2FA must then enrol before anything else. After setup, every user lands on the environments overview (status and live stats per environment); only admins can add, rename or delete environments. Clicking an environment opens its dashboard; the sidebar then lists its deployments (Compose projects), containers, images, networks and volumes for every role. Clicking a container name opens its live logs (last 100–1000 lines or all, optional timestamps, stderr highlighted) for every role. Admins and operators can delete containers (running ones only with Force), unused images, volumes and networks, and remove unmanaged deployments (`compose down`, volumes kept unless chosen). They can also pull images with live progress; Shipir checks every 6 hours (`shipir.images.update-check-interval`) whether a newer image exists in the registry and marks images, deployments and containers with 'Update available'. Viewers only read.

**Single sign-on (OIDC):** admins configure one OpenID Connect provider (Authentik, Keycloak, Entra ID, Google; authorization code + PKCE) under Settings > Single sign-on: issuer, client ID and secret (needs `SHIPIR_ENCRYPTION_KEY`), scopes, the groups claim and which groups map to ADMIN, OPERATOR and VIEWER (highest match wins, no match = login refused). Register `<public origin>/api/auth/oidc/callback` as redirect URI at the provider; the settings page shows the exact value. Behind a reverse proxy set `shipir.oidc.public-base-url` (env `SHIPIR_OIDC_PUBLIC_BASE_URL`, passed through `docker-compose.yml`, default empty = derived from the request) to the public origin. Users are linked by issuer and subject, never by email; unknown users are created only with auto-provisioning on. Local password login can be switched off once SSO works; local ADMINs can still sign in unless `shipir.oidc.break-glass-local-admin=false`.
**SSO-only semantics:** a linked user is SSO-only. They can't change or reset a local password (the Account page hides it and says so; the admin reset is refused), and multi-factor authentication is the identity provider's job: a local TOTP is not asked for at SSO sign-in. Linking an existing account (Settings > Users) means its role then follows the provider's groups at every sign-in, so a manual role change is overwritten and a pre-linked ADMIN is demoted if the mapping says so. The one exception: the last enabled ADMIN is never demoted or locked out by the mapping. The ADMIN role is kept, a `WARN` is logged (no secrets) and an `OIDC_ROLE_KEPT_LAST_ADMIN` audit entry is written.

**Forgotten password:** self-service password reset needs a configured mailer (a `PasswordResetCodeSender` that delivers codes). Shipir has no mail service yet, so out of the box both `/api/auth/password-reset` endpoints answer 404 and store nothing, and the login page hides "Forgot password?" (it asks `GET /api/auth/password-reset` for `{available}`); an ADMIN resets the password under Users instead. With a mailer, the user gets a 256-bit one-time token (single use, stored only as a hash); per account at most 10 failed guesses and 5 issued codes are accepted per 24 hours. If someone burns that budget, an ADMIN resets the password.

**Docker socket (security):** the backend mounts `/var/run/docker.sock` to manage containers on the local Docker host. Access to the Docker socket is effectively root on the host: anyone who can control the backend can control the machine. Therefore only the frontend port is published, the backend has no published port, and the stack should run on a host that only trusted operators can reach. `DOCKER_GID` is the group that owns the socket on the host; the backend user (uid `10001`) joins it through `group_add`. Find it on a Linux host with:

```bash
stat -c %g /var/run/docker.sock                        # prints e.g. 999; put it in .env as DOCKER_GID
```

**Encryption key:** `SHIPIR_ENCRYPTION_KEY` encrypts stored TLS material (AES-256-GCM) at rest. It is optional while only the local Docker host exists. Connections to remote Docker hosts over TCP+TLS require it, and the backend refuses to start if such hosts exist without a valid key. Generate one with `openssl rand -base64 32` (it must decode to exactly 32 bytes). Store it outside git and back it up: losing it makes the stored TLS material unreadable, and changing it breaks decryption of existing data.

**Git credentials are bound to a host.** A credential (Settings > Git credentials) has a host such as `github.com` (optionally `host:port`) and its token is only ever sent to repository URLs on exactly that host, never to redirects to other hosts. A mismatch is a 400. Credentials created before this existed get their host from the deployments that use them only if all of those share one host; otherwise (or if unused) the host stays unset and the credential is refused until an ADMIN sets it. Only an ADMIN can attach a stored credential when creating a Git deployment (others get 403 `ADMIN_REQUIRED`, in the UI and through the AI assistant); OPERATORs can still redeploy it, and the credential id is hidden from them.

**Outbound requests (SSRF protection):** every request Shipir makes to an address an admin or user can configure (notification webhooks, the AI provider base URL, registry login test and realm, TCP environments, and the other user-influenced sinks such as git remotes and the identity provider) goes through one egress policy. By default it refuses loopback, private (RFC 1918, ULA, CGNAT) and unresolvable targets; link-local addresses and cloud metadata endpoints (169.254.169.254 and friends) are refused always. A refused target looks exactly like an unreachable one (webhook test: only `SUCCESS` or `FAILED`, in the response and in the recorded last status, while real event deliveries keep the detailed status such as `HTTP_500` or `TIMEOUT` for debugging; TCP environment test: `UNREACHABLE`, timeouts included), so the test buttons can't map the internal network, and API keys or registry credentials are never sent to a refused host. Self-hosters whose webhook receiver, registry, LLM server or Docker host lives on the LAN set `SHIPIR_EGRESS_ALLOW_PRIVATE_RANGES=true` (`shipir.egress.allow-private-ranges`, default `false`); this is a deliberate opt-in because it also allows loopback and the Docker network.

**Upload size limit:** the bundled nginx accepts request bodies of up to `SHIPIR_MAX_UPLOAD_SIZE` (default `201m`) only on the three upload endpoints (container file upload, image build context, volume restore); every other `/api` route is limited to 8 MB, so an unauthenticated client cannot make nginx spool a large body to disk. A reverse proxy in front of Shipir needs the large limit on those three paths too. The list lives next to the `location` blocks in `frontend/nginx/default.conf.template`, and `check-upload-limit.sh` fails when a backend upload endpoint is missing from it.

**HTTPS and reverse proxy:** Shipir itself speaks plain HTTP on `SHIPIR_PORT`. Put a TLS-terminating reverse proxy in front for anything beyond localhost, and set `SHIPIR_HTTPS=true` in `.env`. That turns on `Secure` for the session and `XSRF-TOKEN` cookies and sends `Strict-Transport-Security` (one year, `includeSubDomains`; browsers then refuse plain HTTP for the domain, so enable it only once HTTPS works). With `SHIPIR_HTTPS=true` the app is unusable over plain HTTP, because browsers do not store Secure cookies there (except on `localhost`). The proxy must forward WebSocket upgrades on `/ws`, send `X-Forwarded-For` and pass the original `Host` header unchanged, port included (the backend checks the browser's `Origin` against it; Caddy and Traefik do this by default, nginx needs `proxy_set_header Host $http_host;`). Shipir sets `Content-Security-Policy` (`default-src 'self'`, WebSocket to the same origin, `frame-ancestors 'none'`), `X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy` and `Permissions-Policy` on every answer, static files and API alike. Caddy (certificates are fetched and renewed automatically):

```
shipir.example.com {
    reverse_proxy 127.0.0.1:8080
}
```

Traefik (labels on the `frontend` service; entrypoint and resolver names are yours):

```yaml
labels:
  - traefik.enable=true
  - traefik.http.routers.shipir.rule=Host(`shipir.example.com`)
  - traefik.http.routers.shipir.entrypoints=websecure
  - traefik.http.routers.shipir.tls.certresolver=letsencrypt
  - traefik.http.services.shipir.loadbalancer.server.port=8080
```

**Login throttling and trusted proxies:** failed logins are throttled per client address and per username. The backend only sees the address of the container in front of it, so `shipir.security.trusted-proxies` (env `SHIPIR_SECURITY_TRUSTED_PROXIES`, comma-separated exact IPs or CIDR ranges such as `172.28.77.0/24`) lists the peers whose `X-Forwarded-For` is believed (the right-most entry that is not itself trusted is the client). `X-Forwarded-For` from any other peer is ignored, so a client cannot pick its own address. The default compose stack works without any lookup: it creates a dedicated network with the fixed subnet `172.28.77.0/24` (override with `SHIPIR_SUBNET` in `.env` if it clashes with an existing network), only nginx and the backend are attached to it, and that subnet is the default trusted range. With the compose file an empty or unset `SHIPIR_SECURITY_TRUSTED_PROXIES` falls back to that subnet. Only without the compose file (or with the Spring property set empty) is the list empty, and then every client shares one address, the limit of 20 failures per 15 minutes applies to everyone together, and any client could lock all others out of login. Do not attach other Compose stacks or containers to the external network `<project>_shipir` (for example `shipir_shipir`): anything on it lands in the trusted range and could forge `X-Forwarded-For` to dodge or poison the throttle. If you put your own proxy in front of nginx, add its address too and make sure it overwrites or appends to a client-supplied `X-Forwarded-For`. **Trade-off:** the per-username lockout (5 failures per 15 minutes) also blocks that user's correct password until it expires, so anyone who knows a username (for example `admin`) can keep that account locked out of login by sending wrong passwords. This is accepted: it stops password guessing, at the price of that denial of service; the lockout is per username and per address, so other users are unaffected, and sessions already signed in keep working.

**Compose process isolation:** `docker compose` runs on the Shipir server with an allow-listed environment only (`PATH`, `HOME`, locale, `TZ`, `TMPDIR`, `DOCKER_CONFIG`, plus the `DOCKER_*` variables Shipir sets per environment). Backend secrets such as `DB_PASSWORD` or `SHIPIR_ENCRYPTION_KEY` are not inherited, so `${DB_PASSWORD}` in a Compose file resolves empty. Because Compose reads files on the Shipir server, non-admin users may only reference files inside the deployment's own directory (`env_file`, `include`, `extends`, `secrets`, `configs`; symlinks are resolved); other deployments' `.env` files and paths like `/proc/self/environ` are rejected with `ADMIN_REQUIRED`. Admins are exempt from the path restriction.

**Reserved `.env` keys:** keys starting with `COMPOSE_` or `DOCKER_` (any case, e.g. `COMPOSE_ENV_FILES`, `COMPOSE_PROFILES`, `DOCKER_HOST`) are refused in a deployment's `.env` for every role, because they change how Shipir runs Compose; this covers saving, adopting and the `.env` a Git repository brings. Every run passes `--env-file <deployment dir>/.env`, and a `.env` that is a symlink is refused. Existing deployments that still have such keys must remove them: deploy, restart and pull fail with `INVALID_ENV`, which names the keys (never the values). InfluxDB deployments installed from the catalog before this change must rename `DOCKER_INFLUXDB_INIT_*` to `INFLUXDB_INIT_*` in `.env` and change the references on the right-hand side in the compose file to match (for example `DOCKER_INFLUXDB_INIT_PASSWORD: ${INFLUXDB_INIT_PASSWORD}`); the container-side names stay as they are. Keep the values, since InfluxDB only reads them on first start.

**Compose host-level settings:** only admins may deploy Compose files that reach the Docker host: `privileged`, `cap_add`, `pid`/`ipc`/`network_mode: host`, `devices`, `security_opt`, `userns_mode`, any bind mount of a server folder or file (relative ones such as `./data` too, the Docker socket, `driver_opts` binds, and `secrets`/`configs` with `file:`) on every environment, a build tagged as an image of the managed proxy, `pre_start` hooks, top-level `jobs` and service `annotations`. Shipir checks the resolved output of `docker compose config`, on every save and every run (deploy, rollback, Git/image auto-update, webhook, AI assistant). Named volumes, `env_file`, build contexts inside the deployment directory and secrets or configs from `environment:`/`content:` stay allowed. Without the ADMIN role a deployment whose containers still have access to files of the server must be stopped before it can be saved or deployed again, and a container that mounts from Shipir's deployment directories cannot be started or restarted. Existing containers with such mounts should be redeployed or recreated by an ADMIN. Automatic runs keep ADMIN rights only while the files are unchanged since an ADMIN deployed them; data that containers write into the deployment directory counts as a change, so automatic updates of such deployments wait for an ADMIN. YAML aliases or top-level merge keys in places that name files are admin-only too. Adopting a running project is refused (422 `RELATIVE_PATHS_NOT_SUPPORTED`) if its Compose file uses relative bind mounts, `env_file` entries or build contexts, because they would resolve against Shipir's stack directory; use absolute paths first. `POST /api/compose/generate` rejects unknown request fields with 400.

Only the frontend port is published. The backend is reachable only from the frontend on the compose network. The frontend starts even if the backend is not up yet; it reconnects on the next request.

Images are published to GitHub Container Registry (`ghcr.io/csstk/shipir-backend` and `ghcr.io/csstk/shipir-frontend`) by the workflows in `.github/workflows/`. A push to `dev` and every pull request runs `ci.yml`: only the tests affected by the change (backend packages and their importers, Vitest files touching changed code; a change to the build setup, migrations or `common/` runs the full suite), the CSP and nginx header checks only when their inputs change, the shell tests when `scripts/` changes, no frontend build, no e2e, no images. A push to `prd` runs `release.yml`: all tests and e2e, and only if they pass, the images are pushed as `latest` and `sha-<full sha>`. A `v*` tag (e.g. `v1.2.3`) runs `tag.yml`, which adds the semver tags (`1.2.3`, `1.2`, `1`; no `major` tag for `v0.x`) to the tested `sha-<commit>` image without rebuilding. Set `SHIPIR_TAG` to pick one.

Branches: `dev` is the default branch where all work lands. `prd` holds released versions and only ever fast-forwards to a `dev` commit. Release: `git push origin dev:prd`, wait until `release.yml` is green, then push the `v*` tag on that commit. If `tag.yml` failed because the image did not exist yet, re-run it with `gh run rerun <id>`.

Deployment files live in the named volume `shipir-stacks`, mounted at `/data/stacks` in the backend (`SHIPIR_STACKS_BASE_DIR`, set in the image). The backend image includes the `docker compose` CLI, which runs as the app user (uid `10001`) and uses the same mounted Docker socket.

Scheduled volume backups are stored in the named volume `shipir-volume-backups`, mounted at `/data/volume-backups` (`SHIPIR_VOLUME_BACKUP_DIR`, set in the image, owned by uid `10001`). Backup and restore are capped at 100 MB (`shipir.volume-backup.max-bytes`, independent of the multipart limits).

Stop the stack with `docker compose -f docker-compose.yml down`. This does not touch the external database or the `shipir-stacks` and `shipir-volume-backups` volumes. Only `down -v` deletes them (for `shipir-volume-backups` that removes all stored volume backups).

### Demo (public credentials, never for real use)

`docker-compose.demo.yml` runs a throwaway stack: PostgreSQL, backend and frontend, with the Spring profile `demo` active. The profile loads seed data (`backend/src/main/resources/db/testdata/`, a repeatable Flyway migration) into the empty database: one user per role, one LOCAL environment, a sample deployment `demo-web` (stopped, not yet deployed) and a few notifications and audit entries.

| User | Password | Role |
|---|---|---|
| `demo-admin` | `Demo-Admin-2026!` | ADMIN |
| `demo-operator` | `Demo-Operator-2026!` | OPERATOR (operate on the demo environment) |
| `demo-viewer` | `Demo-Viewer-2026!` | VIEWER (view only) |

These passwords and the database password in the demo compose file are **public**. Anyone who can reach a demo instance can sign in with them. Do not run the demo profile on an instance with real users, and do not reuse these passwords anywhere. Without the `demo` profile no seed data is applied.

```bash
DOCKER_GID=$(stat -c %g /var/run/docker.sock) docker compose -f docker-compose.demo.yml up --build   # app on http://localhost:8080
docker compose -f docker-compose.demo.yml down -v      # stops the stack and deletes its volumes (database and stack files)
```

`DOCKER_GID` is required as in the hosting stack (see the Docker socket note above); set it in `.env` or inline. The demo uses the same socket mount, so it has the same root-equivalent access to the host.

**Keep the demo on your own machine.** The frontend port is published on `127.0.0.1` only, so it is reachable from this machine and not from your LAN or Wi-Fi. Do not change that to reach it from other devices: anyone who can reach the port can sign in as `demo-admin` with the public password, and from there gain root on the host through the socket. Docker-published ports bypass host firewalls such as ufw, so the loopback bind is the protection. Exposing the demo on the network is a deliberate choice, not a setting to copy: set `SHIPIR_BIND` (for example `SHIPIR_BIND=0.0.0.0` in `.env`) only if you accept that risk. `SHIPIR_PORT` still picks the port. `scripts/demo-compose.test.sh` checks the default bind.

### Locked out of 2FA

Lost authenticator device: log in with a recovery code, or ask another ADMIN to reset your 2FA (Settings > Users).

If the stored 2FA secret cannot be decrypted (typically `SHIPIR_ENCRYPTION_KEY` changed), login, confirm and disable answer `409 TWO_FACTOR_SECRET_UNREADABLE`, and the server logs a warning naming the user (never the secret). In order of preference:

1. Restore the original `SHIPIR_ENCRYPTION_KEY`. Nothing is lost.
2. Another ADMIN resets the affected user's 2FA (Settings > Users); the user enrols again.
3. If the affected user is the only ADMIN, reset it directly in the database (this is a database write, so back up first and stop to think before running it):

```sql
UPDATE users SET totp_secret_ciphertext = NULL, totp_enabled_at = NULL, totp_last_used_step = NULL
 WHERE username = '<admin>';
DELETE FROM user_recovery_codes WHERE user_id = (SELECT id FROM users WHERE username = '<admin>');
```

The next login then needs only the password; if 2FA is required for admins, Shipir asks to enrol again.

### Backup & restore

A backup has three parts: the PostgreSQL database (users, environments, permissions, audit log, notifications, deployment records and their encrypted secrets), the `shipir-stacks` volume (stack files, `.env` files, Git checkouts, config-file backups) and the `shipir-volume-backups` volume (stored scheduled volume backups). The database and the stacks are needed for a complete restore; the volume backups are included so a lost host does not lose them (backups made before this part existed restore without it).

```bash
scripts/backup.sh                       # writes backups/shipir-<UTC time>/ (database.dump, stacks.tar.gz, volume-backups.tar.gz, MANIFEST)
```

The database is external, so `pg_dump` runs on your machine with the PostgreSQL 16 client tools (`pg_dump`, `pg_restore`, `psql`) and connects to `DB_HOST`, like the backend. The script also needs Docker and `openssl`, and reads `DB_*` and `SHIPIR_ENCRYPTION_KEY` from `.env` (it never runs `.env` as code). The backend container must exist (`docker compose -f docker-compose.yml create backend`), but it does not need to run. Without a stop, a stack deployed during the backup may be in the dump but not in the files; stop the backend first (`docker compose -f docker-compose.yml stop backend`) for a fully consistent copy.

The backup is not encrypted and holds the stack `.env` files in plain text, so treat it like a secret: keep it out of git and off shared disks.

**The encryption key.** `SHIPIR_ENCRYPTION_KEY` is not stored in the backup. It is needed for the values the database keeps encrypted: TLS material of TCP hosts, Git and registry credentials, webhook URLs and AI API keys. Keep the key in a password manager, separate from the backups. Losing it has these consequences:

- The database and the stack files still restore, but the encrypted values are unreadable for good. Re-entering them is the only way back.
- With TCP+TLS hosts present, the backend refuses to start without the key. With a different key, decryption fails (`DECRYPTION_FAILED`); without one, features show `ENCRYPTION_KEY_MISSING`.
- `scripts/backup.sh` stores only a SHA-256 fingerprint of the key in `MANIFEST`, and `scripts/restore.sh` refuses to run with a key that does not match it.

**Restore into an empty database.** Restore only onto a fresh, empty database and an empty `shipir-stacks` volume (and an empty `shipir-volume-backups` volume if the backup contains `volume-backups.tar.gz`). The script refuses otherwise. A backend that has already started on the database has run Flyway and must not be used.

1. Create an empty PostgreSQL 16 database and user, and point `DB_*` in `.env` at it. Set `SHIPIR_ENCRYPTION_KEY` to the original key.
2. Create the backend container without starting it: `docker compose -f docker-compose.yml create backend`.
3. Run `scripts/restore.sh backups/shipir-<UTC time>` and type `RESTORE` when asked. The script stops the backend, restores the database with `pg_restore`, then unpacks the stacks and the stored volume backups into their volumes. It never removes a volume.
4. Start the stack: `docker compose -f docker-compose.yml up -d`. Flyway checks the restored schema history on startup.

ADMINs can also download an encrypted export from Settings > Backup. That feature is separate from these scripts, and restoring still follows the procedure above.

What the export contains:
- `manifest.json`
- one `db/<table>.jsonl` per table. Secrets stay encrypted, and password hashes are included.
- the `stacks/` directory

What the export can and cannot restore:
- **It cannot restore the database.** Shipir has no import for the `db/*.jsonl` tables, and no script or UI reads them back. Users, environments, permissions, the audit log and deployment records come back only from the `database.dump` of `scripts/backup.sh`, restored with `scripts/restore.sh`.
- **The `stacks/` directory is plain files.** You can copy it back by hand, but only into an empty `shipir-stacks` volume and with the backend stopped. The procedure above is the supported way to do that.
- **Encrypted values need the original `SHIPIR_ENCRYPTION_KEY`.** The export does not include the key, and a restored secret is unreadable without it.

Use the export for inspection, for moving stack files, or as a record. For a full restore, use the `scripts/backup.sh` / `scripts/restore.sh` pair.

The file is an `openssl enc` stream: AES-256-CBC, with the key derived from the passphrase by PBKDF2-SHA256 at 600000 iterations. A 40-byte integrity trailer follows it. This is an 8-byte salt and then an HMAC-SHA256 over everything before the trailer.

To open an export, check the trailer first, then decrypt. This needs OpenSSL 3 or newer. The `openssl` that ships with macOS is LibreSSL, whose `dgst -mac` support varies by version, so use Homebrew's OpenSSL 3 for this:

```bash
brew install openssl@3
export PATH="$(brew --prefix openssl@3)/bin:$PATH"
export SHIPIR_BACKUP_PASSPHRASE='...'
F=shipir-backup-<ts>.tar.gz.enc
N=$(( $(wc -c < "$F") - 40 ))
MACSALT=$(tail -c 40 "$F" | head -c 8 | od -An -tx1 | tr -d ' \n')
WANT=$(tail -c 32 "$F" | od -An -tx1 | tr -d ' \n')
MACKEY=$(openssl enc -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 -S "$MACSALT" -P -pass env:SHIPIR_BACKUP_PASSPHRASE | sed -n 's/^key=//p')
GOT=$(head -c "$N" "$F" | openssl dgst -sha256 -mac HMAC -macopt hexkey:"$MACKEY" -r | cut -d' ' -f1)
[ "$GOT" = "$WANT" ] || { echo "MAC mismatch: wrong passphrase or corrupted file" >&2; exit 1; }
mkdir -p restore-dir
head -c "$N" "$F" | openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 -pass env:SHIPIR_BACKUP_PASSPHRASE | tar -xzf - -C restore-dir
```

There is no importer for the JSONL tables and none is planned for now (decision 2026-10-28: document only). For a full restore, use `scripts/backup.sh` / `scripts/restore.sh`.

### Backend (Java 25, Spring Boot 4.1.2)

```bash
./backend/mvnw -f backend/pom.xml verify          # Compile and run tests
```

To run the app against the local database, export the variables from `.env` into your shell first. The Spring app does not read `.env` itself:

```bash
set -a; source .env; set +a                       # export all variables from .env (bash/zsh)
./backend/mvnw -f backend/pom.xml spring-boot:run # Run the app on http://localhost:8080 (runs Flyway migrations)
```

In fish, `source .env` fails on the `KEY=value` lines. Export them like this instead (values without quotes, fish would keep them):

```fish
for line in (string match -rv '^\s*(#|$)' < .env); set -gx (string split -m 1 = $line); end
```

Tests don't need these variables: they start their own throwaway PostgreSQL via Testcontainers (or use the sandbox server, see below).

**Which database the backend tests use:** by default `PostgresTestConfiguration` starts a throwaway `postgres:16-alpine` via Testcontainers (Docker required; CI and local runs). If the environment variable `TASKPOD_POSTGRES_JDBC_URL` is set (the Taskpod sandbox, which has a PostgreSQL server but no Docker, e.g. `jdbc:postgresql://127.0.0.1:5432/postgres?user=taskpod`), no container is started: each Spring test context and each migration test creates its own uniquely named `shipir_test_<uuid>` database on that server and drops it again when it closes, and Flyway migrates it as usual (`TestDatabase`). Tests that need the Docker daemon or the `docker` binary are skipped with a JUnit assumption when there is none (`DockerSupport`); CI still runs them. The sandbox's JVM cannot self-attach Mockito's agent, so run the suite there with the agent loaded at startup: `./backend/mvnw -f backend/pom.xml verify -DargLine="-javaagent:$(ls ~/.m2/repository/org/mockito/mockito-core/*/mockito-core-*.jar | grep -v sources | tail -1)"`.

The backend is organized package-by-feature under `backend/src/main/java/dev/bethge/shipir/`.

### Frontend (React + TypeScript + Vite)

```bash
cd frontend

# Install dependencies
pnpm install

# Run the dev server (http://localhost:5173)
# The frontend proxies /api requests to http://localhost:8080 and WebSocket /ws to ws://localhost:8080
pnpm dev

# Run tests once
pnpm test

# Run tests in watch mode
pnpm test:watch

# Build for production
pnpm build

# Lint with oxlint
pnpm lint

# One-time: install the Chromium browser used by the e2e tests
pnpm exec playwright install chromium

# Run the Playwright e2e tests (in e2e/, with /api mocked)
pnpm e2e

# Run the e2e tests in Playwright's UI mode
pnpm e2e:ui

# Screenshot regression tests (needs Docker, except in the Taskpod sandbox): pixel-compare the main pages with the committed baselines in
# e2e/visual-baselines/. Runs inside the official Playwright image (tag taken from pnpm-lock.yaml) so macOS and CI render
# identically. Per page and viewport (375 and 1440 px) it captures the viewport as a user sees it (`<page>-<width>-<scheme>.png`,
# shell included), plus `<page>-<width>-<scheme>-content.png`, the full-height main region, when the page scrolls. Not part of `pnpm e2e`.
pnpm e2e:visual

# After a deliberate UI change: regenerate the baselines (same image), review the PNG diff in git, commit them
pnpm e2e:visual:update
```

A failing screenshot test leaves `expected`, `actual` and `diff` images in `frontend/test-results/` (and an HTML report in `frontend/playwright-report-visual/`); CI uploads both as the `visual-diffs` artifact. Text is rendered with the image's Linux fonts, so the baselines do not look like your Mac; that is intended.

### App template images

Every image tag in `backend/src/main/resources/templates/apps.json` must exist, otherwise Install fails at deploy. Check them (read-only, no pull, needs Docker and network):

```bash
scripts/check-template-images.sh
```

Exit code 1 lists the missing tags. Run it whenever you add or bump a template. Pinning policy: app images use exact tags; official database/broker images (`mysql:8.4`, `mongo:7.0`, `rabbitmq:3.13-management`, `influxdb:2.7`, ...) deliberately float on the maintained minor line to receive patch fixes. MinIO no longer publishes community images on Docker Hub or Quay, so the template uses the community fork `pgsty/minio`.

`scripts/check-template-data-paths.sh` (read-only, pulls missing images, starts nothing) checks that every `VOLUME` an image declares is mounted by its template, so app data is not lost on recreate. Images without a declared `VOLUME` are reported as "not checked"; their data paths are pinned by `TemplateDataPathsTest` instead.

### Repository layout

```
shipir/
├── backend/                          # Java backend (Spring Boot)
│   ├── mvnw, .mvn/                   # Maven wrapper
│   ├── pom.xml                       # Maven configuration (groupId: dev.bethge, artifactId: shipir)
│   └── src/main/java/dev/bethge/shipir/  # Organized package-by-feature
├── frontend/                         # React + TypeScript + Vite
│   ├── src/app/                      # Root, providers, React Query client
│   ├── src/features/                 # Feature folders (containers, deployments, hosts, images, networks, volumes, ...)
│   ├── src/shared/                   # Shared (api, charts, i18n, lib, realtime, styles, ui)
│   └── e2e/                          # Playwright e2e specs; fixtures/api.ts mocks /api; visual.spec.ts = screenshot baselines
├── README.md                         # This file
├── CLAUDE.md                         # Development rules and architecture
└── HANDOFF.md                        # Planning context
```

### Tasks

Tasks are tracked with [beads](https://github.com/steveyegge/beads). Run `bd ready` to see available work, or see [`CLAUDE.md`](CLAUDE.md) for agent-specific instructions.

