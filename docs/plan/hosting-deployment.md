# Hosting and deployment plan for remote web access (#195)

This is a specification, not a status report: nothing here has been provisioned
yet. It describes the topology the first remote web release will use, the
release conditions that gate it, and the local boundary that stays in force
until every condition holds. The owner's Mac pilot (#44, [D2](decisions-for-maxim.md#d2-pilot-audience-hosting-and-distribution))
is unchanged by this plan.

**Owner decision (2026-12-20, #195 Q1 = A).** The first remote web release is
planned as an Oracle Cloud VM with an HTTPS reverse proxy, containerized web
and Spring Boot services, private PostgreSQL storage, protected deployment
approval, and backup and rollback. Signed-in account access is required before
the web application is exposed remotely.

## 1. Current local topology

Today the browser companion is a local-only stack on the owner's Mac:

```mermaid
flowchart LR
    B["Browser<br/>http://127.0.0.1:4173"] -->|"same-origin GET / POST"| P["Node companion proxy<br/>web/server.mjs, binds 127.0.0.1:4173"]
    P -->|"POST /api/v1/lookups, loopback http"| A["Spring Boot backend<br/>binds 127.0.0.1:8080"]
    A --> D[("PostgreSQL 18<br/>Docker Compose, 127.0.0.1:55432")]
```

The current request path is browser → Node proxy → Spring Boot → PostgreSQL:

1. **Browser** loads the companion page from the Node proxy at
   `http://127.0.0.1:4173` and posts a lookup to the same origin.
2. **Node proxy** (`web/server.mjs`) serves an exact static allowlist and
   forwards exactly one route, `POST /api/v1/lookups`, rebuilding the upstream
   request: the upstream `Host` comes from its configured backend origin
   (default `PHRASEMATCH_BASE_URL=http://127.0.0.1:8080`), the browser's
   `Origin` is dropped, and only `Content-Type` and `Accept` are forwarded. The
   response is streamed through unbuffered so SSE frames reach the browser as
   the backend flushes them.
3. **Spring Boot backend** (`backend/`, `application.yml`) binds
   `server.address: 127.0.0.1` on port 8080 and answers the lookup route with
   semantic SSE.
4. **PostgreSQL** holds card documents and lookup history, published to
   `127.0.0.1:55432` by `compose.yaml`.

Two independent loopback checks enforce the local boundary:

- **Proxy checks** (`web/server.mjs`): the browser request's `Host` must be the
  service's own loopback host and port; a present `Origin` must equal the
  origin formed from that `Host` (so `127.0.0.1` and `localhost` are different
  origins). A refused `Host` or `Origin` is answered 403 without contacting the
  upstream. The upstream target itself is validated at startup:
  `parseBackendUrl` accepts only an http URL on a loopback host with no path,
  so `http://example.com:8080` is refused before a proxy connection is opened.
  Regression tests: `web/server.test.mjs` — "binds the default companion
  listener to IPv4 loopback", "refuses non-loopback, non-http and
  path-carrying URLs", "never forwards a request whose Host is refused",
  "never forwards a request whose Origin is refused", and "the real lookup
  client consumes the proxied stream end to end".
- **Backend checks** (`backend/src/main/kotlin/app/phrasematch/http/ApiRequestGuard.kt`):
  independently of the proxy, every `/api/v1` request must name a *literal*
  loopback authority (an address in `127.0.0.0/8`, `::1`, or `localhost` — a
  host name is never resolved) whose port is the port the request arrived on,
  and a present `Origin` must name the service's own origin. The guard also
  caps request bodies at 32 KiB before decoding. A refused request stops there:
  nothing is decoded and no controller runs.

**Why a tunnel is not enough.** These controls establish *location*, not
*identity*. They refuse foreign Hosts and Origins, but any process that can
reach the listener — through a public tunnel that makes the service appear at a
public address, or from any other machine routed to it — presents a local
`Host` and satisfies the checks identically. Nothing asks *who* is calling.
So if the current unauthenticated service were forwarded through a public
tunnel today, every remote caller would arrive looking exactly like the owner's
browser: the loopback checks would pass, no sign-in would exist, and the
intended "only the owner, on this Mac" boundary would be bypassed without any
check firing. That is why remote exposure waits for the account and sign-in
conditions in §6.

## 2. Proposed hosted topology (Oracle Cloud VM, owner choice A)

The hosted deployment runs on a provisioned Oracle Cloud VM in the owner's OCI
tenancy, separate from the owner's development Mac. The Mac pilot and the
hosted service never share a database or a process.

```mermaid
flowchart LR
    U["Remote browser<br/>https://host.example"] --> R["HTTPS reverse proxy<br/>TLS termination, port 443"]
    R -->|"private network"| W["Web companion container<br/>companion proxy"]
    W -->|"private network"| S["Spring Boot container"]
    S --> DB[("PostgreSQL<br/>private, not published publicly")]
    OCI["OCI secret store / deployment approval"] -.-> S
    OCI -.-> DB
```

### 2.1 HTTPS termination and network exposure

- A reverse proxy on the VM terminates HTTPS for the public hostname and is
  the only publicly reachable listener. Only ports 80/443 are open in the VM's
  security list; the web companion port, the backend port, and the database
  port are bound to the VM's private interface and are never published.
- The reverse proxy forwards to the web companion container over the VM's
  private network and is the only route to it. The public entry point is
  authenticated application access (§5), not network position: reaching the
  hostname is not enough to use the service.
- TLS certificates are provisioned and renewed for the public hostname as part
  of deployment operations, not per release.

### 2.2 Services and containers

- The web companion (`web/server.mjs`) and the Spring Boot backend
  (`backend/`) run as containers on the VM, built from images published by the
  same CI that gates `main`. The Node proxy keeps its current contract: it
  serves the companion page and forwards `POST /api/v1/lookups` to the
  backend.
- The existing loopback checks are loopback-only today and this ticket does
  not change them or the bind addresses: the proxy accepts only
  `127.0.0.1:<port>`/`localhost:<port>` Hosts and only loopback upstreams
  (`parseBackendUrl`), and `ApiRequestGuard.kt` accepts only loopback
  literals. A VM private-interface bind (§2.1) is therefore *not* covered by
  the current checks. Handling hosted bind and Host values is later deployment
  work that must not silently widen what the checks accept; remote exposure
  stays blocked until that work exists and ships with sign-in.

### 2.3 Private database connectivity

- PostgreSQL runs on the VM with private storage only: no public listener, no
  published port, reachable only by the backend container on the private
  network. This preserves the local topology's rule that nothing but the
  backend talks to the database, and it is a release condition in §6.
- The database is persistent block storage on the VM, not container-local
  disk, so a container replacement does not lose data.

### 2.4 Configuration and secret ownership

- Hosted-only configuration (public hostname, TLS paths, private service
  addresses, database credentials) lives in OCI configuration and the
  deployment approval environment, owned by the owner's OCI tenancy. Secrets
  — database credentials, session-signing material from #155, Google OAuth
  client credentials from #159 — are injected at deploy time and never
  committed to this repository.
- The repository keeps only the non-secret defaults it needs for local
  development. The local development configuration is what exists today:
  `web/server.mjs` binds `127.0.0.1:4173` and defaults its upstream to
  `http://127.0.0.1:8080`; `application.yml` binds `127.0.0.1:8080` and points
  at the Compose database at `127.0.0.1:55432` with the fixed local
  `phrasematch` credentials; `compose.yaml` starts that database loopback-only.
  The hosted configuration differs in the bind and publish addresses, the
  credential source, and the TLS-terminating entry point — it does not change
  the local files' behavior, and the local files remain the default when no
  hosted overrides are set.

### 2.5 Application artifact delivery

- Releases are container images, not source copies on the VM. CI builds and
  tags images from the same commits that pass CI on `main`; a release
  deploys exactly one named image tag per service. The VM pulls that tag and
  nothing else, so what is running is always traceable to a commit.

### 2.6 Migration ordering

- Spring Boot runs Flyway migrations at startup (as locally), so the
  deployment procedure orders releases database-first: the new backend
  migration runs against the persistent database, then the new backend image
  serves traffic, then the web image (which depends only on the HTTP
  contract, not the schema). A migration must be backward-compatible with the
  currently serving backend version, so that migration and cutover can fail
  independently without losing the running service.

### 2.7 Readiness checks

- A release is only switched into the public path after readiness passes:
  the backend's Actuator readiness group (process readiness plus the database
  health indicator, per `application.yml`) reports ready, and the public
  hostname answers the companion page over HTTPS. The independent liveness at
  `GET /health` is the ongoing health signal for the running service. The
  reverse proxy routes to a service only once it is ready, so a failing
  release does not take the entry point down with it.

### 2.8 Rollback and database recovery

- **Rollback** redeploys the previous named image tag. Because migrations are
  backward-compatible (§2.6), rolling the application back does not require a
  schema rollback; a schema change is undone by a forward migration, not by
  downgrading under a new schema.
- **Database recovery** is from scheduled backups of the persistent volume:
  the deployment procedure includes a periodic backup, a documented restore
  test before any release is declared recoverable, and a restore point that
  keeps the database private during recovery. Application rollback and
  database recovery are separately required (§6): a release is not deployable
  while either is undefined.

## 3. Deployment lifecycle

The deployment procedure for one release, from commit to switched-over
service:

1. **Build.** CI on `main` produces tagged images for the web companion and
   the backend. The release names one image tag per service.
2. **Approve.** Deployment to the VM requires the owner's protected approval
   step; no image reaches the VM without it.
3. **Migrate and start off-path.** The new backend image starts against the
   persistent database, runs Flyway, and passes its readiness group (§2.7)
   while still outside the public path.
4. **Switch.** The reverse proxy moves the public path to the ready new
   service. Failure at any earlier step leaves the previous release serving.
5. **Verify.** The public hostname serves the companion page over HTTPS and a
   lookup completes end to end; the running image tags match the release.
6. **Roll back if needed.** Redeploy the previous tag (§2.8); recovery from a
   bad migration or lost volume follows the database recovery procedure.

This lifecycle is specified, not performed: no release has run against the VM
yet, and this plan claims no run results.

## 4. Remote access

Remote access is the authenticated HTTPS entry point of §2.1: the public
hostname behind TLS, routing through the reverse proxy to the web companion
and backend on the private network, with no direct public database access and
no public tunnel to the Mac. Two rules follow from the owner's decision:

- **Accounts first.** The web application is not exposed remotely until
  signed-in account access is required at the entry point (§5). Until then,
  remote access remains local on the owner's Mac under the current
  loopback-only topology of §1.
- **No identity bypass.** A tunnel or port forward that presents a foreign
  caller as local (§1) does not count as the remote access condition: the
  entry point must authenticate the caller itself, which is what #155 and
  #159 provide.

## 5. Account authentication and its related issues

This ticket implements none of the account work; it records the relationship
and the requirements the hosted entry point must meet.

| Issue | Scope | Relationship to this plan |
|---|---|---|
| #155 | Issue and resolve anonymous sessions | Supplies the session mechanism the hosted entry point uses: a server-issued session identity attached to every request, and anonymous installation sessions for first use before sign-in. |
| #156 | Scope server history and preferences to the current principal | Makes history and preferences per-principal, so one signed-in user's data is invisible to another. |
| #159 | Exchange verified Google identity for account sessions | Establishes signed-in account access: a verified Google identity becomes an account session, which is what the release condition "sign-in" measures. |
| #163 | Authorize administrators and isolate local corrections | Separates administrator authority from ordinary accounts and keeps local corrections from crossing user or trust boundaries. |

**Anonymous installation sessions vs signed-in account access.** An anonymous
installation session (#155) identifies one installed client for first use: it
is issued automatically, proves nothing about who the user is, and carries no
verified identity. Signed-in account access (#159) attaches a verified Google
identity to the session: it is the identity the hosted entry point requires
before the web application is exposed remotely, and the principal #156 scopes
data to. The hosted release treats them as different states: anonymous
sessions may exist for continuity during sign-in, but a publicly served
account's data belongs to the signed-in principal, not to the installation.

**Legacy unscoped history and local correction routes.** The current service
has no principal: `lookup_history` rows and saved corrections are global, and
the routes that serve them were designed for the single-owner local
installation. The hosted entry point prevents access to them by requiring a
signed-in principal at the edge (§4): before the proxy or backend serves
history or correction routes to a public caller, the caller's session must
resolve to an account, and the routes must resolve data scoped to that
principal (#156). Pre-existing unscoped rows are installation-local data of
the Mac pilot; they are not automatically exposed to hosted accounts, and the
deployment procedure does not migrate them into the hosted database as part of
the first release. Correction routes owned by local-only workflows (#163)
stay unavailable at the hosted entry point until their administrator
authorization and isolation are defined.

## 6. Release criteria

Remote web access ships only when **all five conditions hold, each
independently required**:

```text
hostingReady && deploymentReady && remoteAccessReady && accountsReady && signInReady
```

| Condition | Required, independently |
|---|---|
| **hostingReady** | A provisioned target (the §2 Oracle Cloud VM) with a persistent database (§2.3). A plan without a provisioned target does not count. |
| **deploymentReady** | A repeatable release procedure (§3) and a recovery procedure — application rollback and database restore, both defined and tested (§2.8). |
| **remoteAccessReady** | An authenticated HTTPS entry point (§4) with no direct public database access. A tunnel to the Mac alone does not satisfy this. |
| **accountsReady** | Server-side identities for users (#155) and isolated per-principal data (#156): the server, not the client, decides who each request belongs to. |
| **signInReady** | Sign-in that establishes and revokes authenticated sessions (#159): a verified identity produces a session, and revocation ends it. |

This is a documented release rule, not a new runtime switch: nothing in the
code evaluates it today, and this plan adds no feature flag. **Any condition
left false keeps web access local on the owner's Mac** — the loopback-only
topology of §1 remains the whole service. Examples: hosting and HTTPS are
available but sign-in is unfinished, so web access remains local; account
sign-in works but deployment rollback is undefined, so the remote release
remains blocked.

The conditions are ordered by dependency in practice — hosting before remote
access, accounts before sign-in as the exposure gate — but none of them may
be traded for another: a satisfied condition never compensates for an
unsatisfied one.
