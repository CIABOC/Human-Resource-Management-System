# Application Infrastructure Requirements — CIABOC HRMS

**Prepared for:** Lanka Government Cloud (LGC) shared-tenant request (to be consolidated with other applications)
**Application version assessed:** 0.1.0 (repository `main`, commit `a28355f`, 27 Nov 2026)
**Method:** Inspection of source code, Maven/npm manifests, Spring configuration, Flyway migrations, Dockerfiles,
Docker Compose, Nginx configuration and project documentation. No application code was changed. No secret values are
reproduced in this report.

Legend used throughout: **[Confirmed]** = read directly from the codebase · **[Estimate]** = sizing judgement by the
assessor · **[TBC]** = needs confirmation from CIABOC / developers.

---

## 1. Application Overview

| Item | Detail |
|---|---|
| Name | CIABOC HRMS (Human Resource Management System) |
| Owner | Commission to Investigate Allegations of Bribery or Corruption (CIABOC), Sri Lanka |
| Purpose | End-to-end HR for CIABOC staff: establishment and cadre, employee records, leave and attendance, payroll and benefits, recruitment, performance appraisal, training, transfers/separation/retirement, letters and certificates, personal-file digitization, reports, audit |
| Source of scope | CIABOC HRMS Concept Note (28 Aug 2026), SRS v0.1 (16 Nov 2026), performance-appraisal wireframes |
| Development team | Contributors in Git history: 2 developers (repository `CIABOC/Human-Resource-Management-System` on GitHub). Organisational ownership (CIABOC ICT vs vendor) **[TBC]** |
| Architecture | **Modular monolith**: one Spring Boot API (≈250 Java classes in ~20 domain modules), one React single-page application, one PostgreSQL database. Not microservices. |
| Maturity | Release 0.1.0, pre-UAT. Several go-live items open (see §10). |

### Technology stack [Confirmed]

| Layer | Technology | Version |
|---|---|---|
| Frontend | React, TypeScript, Vite, React Router, i18next (English / Sinhala / Tamil), Recharts, Axios | React 18.3.1, TS 5.6.3, Vite 5.4.11 |
| Frontend build | Node.js | 20 (Docker image `node:20-alpine`) |
| Backend | Spring Boot (Web, Data JPA, Validation, Security, Mail, Actuator), Java | Spring Boot 3.4.5, Java 21 (Temurin JRE) |
| Backend libraries | jjwt 0.12.6 (JWT), Apache POI 5.3.0 (Excel), OpenPDF 2.0.3 (PDF), springdoc-openapi 2.8.6 | — |
| Build | Maven | 3.9.9 |
| Database | PostgreSQL + Flyway migrations | PostgreSQL 16 (`postgres:16-alpine`) |
| Web server / reverse proxy | Nginx | 1.27-alpine |
| Optional | ClamAV antivirus daemon (upload scanning) | `clamav/clamav:1.4` |
| Packaging | Docker images + Docker Compose | — |

### Components and responsibilities [Confirmed]

| Component | Container | Responsibility |
|---|---|---|
| **web** | `ciaboc-hrms/web` (Nginx) | TLS termination (TLS 1.2/1.3), HTTP→HTTPS redirect, serves the compiled SPA, reverse-proxies `/api/*` to the backend, security headers (HSTS, CSP, X-Frame-Options), per-IP rate limiting on sign-in, public and API routes, blocks `/actuator` and API docs from the edge |
| **backend** | `ciaboc-hrms/backend` (Java 21) | REST API on port 8081; business logic for all HR modules; JWT/OTP authentication and RBAC; workflow/approval engine; Excel/PDF report generation; file storage on local volume; outbound e-mail/SMS queue; scheduled jobs; Flyway schema migration on start-up |
| **db** | `postgres:16-alpine` | 152 tables across 21 versioned migrations; append-only hash-chained audit log enforced by triggers; payroll lock triggers |
| **clamav** (optional, Compose profile `av`) | `clamav/clamav:1.4` | Scans uploaded files over TCP 3310 when `CLAMAV_ENABLED=true` |
| File volume | Docker volume `file-data` → `/data/files` | Uploaded documents, digitized personal files, attachments (stored by year/month) |

---

## 2. Infrastructure Requirements

### Sizing basis

- No concurrent-user, headcount or transaction figures exist in the codebase or project documents; the project plan lists
  "performance tests at the confirmed user numbers" as a go-live task. All sizes below are **[Estimate]** for a
  single-institution internal HR system and must be re-validated once user numbers are confirmed.
- The JVM is started with `-XX:MaxRAMPercentage=75`, so its heap scales with the memory given to the container.
- Report exports (Apache POI / OpenPDF) are built in memory and are the main CPU/RAM peaks in the API.
- ClamAV holds its signature database in memory (typically ~1.5–3 GB during signature reloads); this is the single
  largest RAM item if virus scanning is enabled.
- The largest storage driver is **file uploads**, especially the personal-file digitization module (FR-EXT-011); upload
  limit is 10 MB per file (Nginx allows 12 MB).

### Production [Estimate]

| Component | vCPU min / rec | RAM GB min / rec | Storage | OS | Instances | Reason |
|---|---|---|---|---|---|---|
| Application VM (Docker: web + backend + clamav) | 2 / 4 | 4 / 8 | 40 GB SSD system/images + **100 GB** encrypted data disk for file volume (min 50 GB) | Ubuntu Server 24.04 LTS or RHEL 9 (any Linux with Docker Engine ≥ 24 + Compose v2) | 1 (2 only if HA is required, see §8) | JVM API ~1.5–3 GB heap for report generation; Nginx is negligible; ClamAV needs ~2–3 GB when enabled. 4 GB minimum is only viable with ClamAV **disabled** or moved to a shared scanning service |
| PostgreSQL 16 | 2 / 4 | 4 / 8 | 50 GB min / 100 GB rec SSD (encrypted) + backup space | Shared managed PostgreSQL service, or Linux VM | 1 (+1 standby if HA) | HR/payroll workload on 152 tables; app pool max 15 connections; audit log grows continuously |

### Testing / UAT / Staging [Estimate]

| Component | vCPU min / rec | RAM GB min / rec | Storage | Instances | Reason |
|---|---|---|---|---|---|
| Application VM (web + backend + clamav) | 2 / 2 | 4 / 6 | 40 GB SSD + 30 GB data | 1 | Same images as production for UAT, performance and penetration testing; ClamAV should be enabled here to test it |
| PostgreSQL 16 | Shared | 2 / 4 | 30 GB | Separate database on shared non-prod cluster | Holds anonymised or trial-migrated legacy data (DR-06) |

For the performance-test window, temporarily scale UAT to production size rather than keeping it permanently large.

### Development [Estimate]

| Component | vCPU min / rec | RAM GB min / rec | Storage | Instances | Reason |
|---|---|---|---|---|---|
| Dev/integration VM (all containers incl. db) | 2 / 2 | 4 / 4 | 40 GB SSD | 1 | Shared integration environment only. Developers build and test locally (backend tests use embedded PostgreSQL, no Docker needed). Can be omitted if CIABOC prefers local-only development |

---

## 3. Database and Storage

| Item | Requirement |
|---|---|
| Engine | **PostgreSQL 16** [Confirmed]. Standard PostgreSQL only — no extensions required [Confirmed]. |
| Privileges | The application role must own its schema: Flyway runs DDL at every start-up, and migrations create PL/pgSQL functions and triggers (audit immutability, payroll locks) [Confirmed]. A dedicated database + owner role is required; superuser is not. |
| Schema | 152 tables, 21 versioned migrations (V1–V100); Hibernate `ddl-auto: validate` [Confirmed] |
| Time zone | Asia/Colombo for DB sessions and JVM [Confirmed] |
| Connections | HikariCP max 15 per API instance (`DB_POOL_SIZE`) [Confirmed] |
| Initial DB size | ~1–5 GB in year 1 [Estimate — depends on headcount and attendance-event volume] |
| DB growth | Main growth drivers: attendance check-in/out events, audit log (append-only, cannot be deleted by the app), payroll lines, outbound message queue. Retention periods per record class are **not yet set** (NFR-RET-01) [TBC] |
| File/object storage | Local filesystem volume (`/data/files`) — **not** S3/object storage [Confirmed]. Requires a persistent, encrypted block volume (the code relies on volume-level encryption at rest, NFR-SEC-03). Start 50–100 GB; growth driven by digitized personal files [Estimate]. If more than one API instance is ever run, this must become a shared filesystem (NFS) or the code must be changed to object storage. |
| Caching | No Redis/Memcached or external cache [Confirmed]. Not required. |
| Backup — database | Daily full backup (`pg_dump` or snapshot) + WAL archiving for point-in-time recovery [Recommended]. RPO/RTO not yet agreed [TBC]. |
| Backup — files | Daily backup of the file volume, taken consistently with the DB backup (DB rows reference file paths). |
| Backup protection | Backups contain highly sensitive personal and payroll data: must be encrypted, access-restricted, and kept off the primary storage. Restore must be tested before go-live (listed in project plan). |

---

## 4. Deployment Requirements

| Item | Requirement |
|---|---|
| Method | **Docker Compose on a Linux VM** [Confirmed — `docker-compose.yml`]. Kubernetes is not required and no manifests exist. |
| Runtime on host | Docker Engine + Docker Compose v2. No Java/Node needed on the host (multi-stage builds). |
| Images | Built from source: `maven:3.9.9-eclipse-temurin-21` → `eclipse-temurin:21-jre-alpine`; `node:20-alpine` → `nginx:1.27-alpine`; plus `postgres:16-alpine`, `clamav/clamav:1.4` from Docker Hub. |
| Image source | Either (a) internet access from the build VM to Docker Hub, Maven Central and npm registry, or (b) build in CI and push to a private registry the VM can pull from [Recommended]. |
| Web server / reverse proxy | Nginx bundled in the `web` image, terminates TLS and needs certificate files mounted at `nginx/certs/`. Can sit behind a shared LGC load balancer/reverse proxy (see §5/§7). |
| Health checks | `GET /healthz` (Nginx), `GET /actuator/health/readiness` (API, internal) [Confirmed] |
| Configuration | Environment variables via `.env` (DB connection, JWT secret, token lifetimes, CORS origin, bootstrap admin, SMTP, ClamAV, SMS gateway URL/key). `SPRING_PROFILES_ACTIVE=prod` mandatory in UAT/production. |
| CI/CD | **None present** in the repository (no GitHub Actions/GitLab/Jenkins pipeline) [Confirmed]. Required: a pipeline that runs `mvn test`, `npm run typecheck && npm test`, builds and scans images, pushes to a registry, and deploys to UAT then production with approval. Can use a shared tenant CI runner and registry. |
| DB migrations | Automatic via Flyway on API start-up; no separate migration job. |

### Background services and scheduled jobs [Confirmed]

All run **inside the API process** (Spring `@Scheduled`), not as separate services:

| Job | Schedule (Asia/Colombo) |
|---|---|
| Outbound e-mail/SMS dispatch | every 30 s |
| Workflow escalation/timeout check | hourly |
| Attendance nightly processing | 01:30 daily |
| Expired session/token cleanup | 02:15 daily |
| Vacancy alert scan | 06:15 daily |
| Benefit expiry check | 06:30 daily |
| Retirement notices | 06:30 daily |
| Performance-review reminders | 07:30 daily |
| Verification rate-limit cleanup | every 10 min |

There is no distributed lock (e.g. ShedLock); running two API instances would execute every job twice.

---

## 5. Networking

### Ports and flows [Confirmed unless marked]

| Flow | Port / protocol | Direction | Notes |
|---|---|---|---|
| Users → web (Nginx) | 443/TCP HTTPS (HTTP/2) | Inbound | Only published service |
| Users → web | 80/TCP HTTP | Inbound | Redirects to HTTPS and serves `/healthz`; can be closed if the LB redirects |
| web → backend | 8081/TCP HTTP | Internal (Docker network) | Not exposed on the host |
| backend → PostgreSQL | 5432/TCP | Internal / private subnet | Must not be reachable from outside the app subnet |
| backend → ClamAV | 3310/TCP | Internal | Only if enabled |
| backend → SMTP relay | 587/TCP (STARTTLS) by default | Outbound | OTP codes and notifications. Approved CIABOC/government relay [TBC] |
| backend → SMS gateway | 443/TCP HTTPS | Outbound | URL and API key configured by environment; provider [TBC] |
| ClamAV → signature mirrors | 443/TCP | Outbound | `freshclam` signature updates; needs internet or an internal mirror |
| Attendance devices / middleware → API | 443/TCP | Inbound | Batches posted to `/api/attendance/device-events` with an authenticated user token; device model and network path [TBC] |
| Load balancer health probe → web | 80 or 443 `/healthz` | Inbound | — |
| Admin access → VMs | 22/TCP SSH | Inbound from bastion/VPN only | — |
| Backup service → DB/VM | per LGC backup agent | — | — |

### Exposure

| Component | Exposure |
|---|---|
| web (Nginx) | Reachable by users. **Whether HRMS must be internet-facing or limited to the CIABOC network/VPN is [TBC]**. Recommended: CIABOC network/VPN only, as this is internal HR data. Note `/api/public/*` (certificate/letter verification without login) is designed for third parties, so if verification must work externally, only that path needs public exposure. |
| backend, db, clamav | Private only (Compose already places them on an `internal: true` network) |

### Other networking requirements

| Item | Requirement |
|---|---|
| Domain | One FQDN, e.g. `hrms.ciaboc.gov.lk` [TBC]. CORS origin (`PUBLIC_ORIGIN`) must match it. Separate FQDN for UAT (e.g. `hrms-uat.ciaboc.gov.lk`). |
| Static IP | One private static IP per VM. One public IP **only** if internet exposure is approved — or none, using the shared LGC load balancer/WAF IP. |
| Firewall | Allow 443 (and optionally 80) to web from approved sources; allow 5432 only from the app VM to the DB; SSH only from bastion; outbound allow-list to SMTP relay, SMS gateway, ClamAV mirror, and (build-time) container/package registries. Deny all else. |
| Internet egress | Runtime: SMTP, SMS, ClamAV updates only. Build-time: Docker Hub, Maven Central, npm registry (not needed on the VM if images come from a private registry). Fonts are bundled locally; the SPA loads nothing from CDNs (CSP `default-src 'self'`). |
| Load balancing | Not required for a single instance. If a shared LB is placed in front: pass through or re-encrypt to 443, preserve client IP (Nginx rate limiting uses client address and sets `X-Forwarded-For`; Nginx `real_ip` config will need the LB address range), allow 12 MB request bodies and 120 s read timeout. |
| Other applications | Planned integrations, all switchable and currently **off** except e-mail: CIABOC SSO/IAM (INT-01), SMS (INT-03), attendance devices (INT-04), finance/bank (INT-05), insurance (INT-06), pension/statutory (INT-07), digital signature (INT-08), government identity exchange (INT-09), other CIABOC applications (INT-10 — must never expose asset-declaration data), security-operations log forwarding (INT-11). Endpoints and protocols [TBC]. |

---

## 6. Security and Authentication

| Item | Detail |
|---|---|
| Authentication | Local username + password, then a 6-digit one-time code by e-mail/SMS (5-min expiry, 5 attempts). Account lockout after 5 failed attempts for 15 min. Stateless JWT access token (30 min) + rotating refresh token stored in the DB (8 h). [Confirmed] |
| Authorization | Role-based access (permission authorities per endpoint) plus data scope (institution / own division / self) and restricted records applied to lists, reports and exports. Maker-checker workflow; requesters cannot approve their own requests. [Confirmed] |
| SSO / Keycloak / Entra ID | **Not implemented.** The design expects replacement of local sign-in by the "CIABOC SSO/IAM platform" (INT-01, Must-have before go-live per project plan). The product (Keycloak, Entra ID, other) is **[TBC]**. If LGC offers a shared Keycloak/OIDC service, HRMS should use a dedicated realm/client — this requires development work (OIDC resource-server/login flow and role mapping). |
| TLS | Nginx terminates TLS 1.2/1.3 with HSTS. Production needs a CA-issued certificate for the HRMS FQDN (the repo only generates a self-signed cert for local/UAT). If a shared LB terminates TLS, traffic LB → Nginx should still be re-encrypted. |
| Secrets | Required secrets: DB password, JWT signing secret (base64, ≥32 bytes), bootstrap admin password, SMTP credentials, SMS API key. Currently supplied by a `.env` file on the host. Recommended: LGC secrets manager/vault if available, or at minimum a root-only `.env` with restricted SSH access. **Note:** `application.yml` contains fallback default values for the DB password and JWT secret intended for development — production must always set the environment variables, and the defaults should be removed (developer action). |
| Audit | Append-only, hash-chained audit log; DB triggers block UPDATE/DELETE/TRUNCATE. Viewing and exporting are audited. [Confirmed] |
| File security | Extension allow-list, path-traversal checks, optional ClamAV scanning; encryption at rest delegated to the storage volume. |
| Edge hardening | Rate limits: sign-in 10/min/IP, public verification 30/min/IP, API 20 req/s/IP; CSP, X-Frame-Options DENY; actuator and API docs blocked at the edge. [Confirmed] |
| Developer access | No developer access to production data. Developers need UAT/dev VM access (SSH via bastion/VPN), registry push, and read-only production logs if approved. |
| Administrator access | LGC/CIABOC ops: SSH via bastion with MFA, Docker admin, DB admin through private network only. In-app "System Administrator" role is configuration-only and cannot see HR content by design. |
| Data sensitivity | **High.** Personal data, NIC numbers, salaries, bank details, disciplinary/separation data and restricted records of an anti-corruption commission's staff (including investigators). DPIA, threat model and independent penetration test are listed as go-live tasks but not yet done [Confirmed in project plan]. |
| Isolation | Required: separate VMs (or at minimum separate network segment/security group) from other tenants' applications; separate database and DB role; encrypted volumes and backups; no shared OS-level access with other applications' teams. |

---

## 7. Shared Infrastructure Opportunities

| Resource | Share? | Conditions |
|---|---|---|
| PostgreSQL server | **Yes, conditionally** | Separate database, separate owner role, TLS connections, `pg_hba` restricted to the HRMS app subnet, encryption at rest, per-database backups. If LGC policy or CIABOC's DPIA rules out co-location with other agencies' data, use a dedicated instance (2 vCPU / 4–8 GB). Non-production DB can share a non-prod cluster. |
| Authentication (Keycloak/OIDC) | **Yes** | Dedicated realm or client for CIABOC; requires the INT-01 development work. |
| Reverse proxy / load balancer / WAF | **Yes** | Shared LB in front of HRMS Nginx; keep HRMS Nginx (holds the app's CSP, rate limits and SPA routing). Must forward client IP. |
| Monitoring / logging | **Yes** | Container stdout logs, `/actuator/health` (internal), host metrics. Logs may contain usernames and record IDs — send to an access-controlled index. Security-event forwarding to a SOC is a planned integration (INT-11). |
| Backup service | **Yes** | Encrypted, access-restricted backup vault; separate retention policy for HRMS. |
| Container registry and CI runners | **Yes** | Private repository/namespace for `ciaboc-hrms/*`. |
| ClamAV / antivirus | **Yes** | A shared ClamAV daemon reachable on 3310 from the app subnet removes ~2–3 GB RAM from the HRMS VM. |
| SMTP relay / SMS gateway | **Yes** | Government/CIABOC-approved relays. |
| Container infrastructure (shared K8s) | **Possible, not required** | App is containerised but ships only Compose; moving to a shared cluster needs manifests, a persistent volume for files, and secrets wiring. Single-instance limits in §8 still apply. |
| **Dedicated** | Application VM (web + backend) | Holds decrypted sensitive HR/payroll data and file uploads in a local volume; should not share an OS with other agencies' workloads. |
| **Dedicated** | File storage volume | Sensitive personal documents; encrypted volume attached only to the HRMS VM. |

---

## 8. Scalability and Availability

| Item | Assessment |
|---|---|
| Concurrent users | **Unknown — not stated in code or documents [TBC].** User population is CIABOC employees plus HR/finance/management roles. |
| Workload pattern [Confirmed from code] | Interactive CRUD and approvals; spikes at month-end payroll runs and report/Excel/PDF exports; nightly attendance processing at 01:30; e-mail dispatch every 30 s. No streaming, no heavy batch analytics. |
| Vertical scaling | **Primary strategy.** Increase vCPU/RAM of the app VM and DB. JVM heap follows container memory automatically. |
| Horizontal scaling | **Not supported without code changes.** Blockers: (1) scheduled jobs have no distributed lock and would run on every instance; (2) uploads are stored on local disk; (3) the public-verification rate limiter is held in memory. Authentication itself is stateless (JWT) and DB-backed refresh tokens, so it would scale. |
| High availability | Not designed in: one API instance, one DB. Achievable later with a DB standby (streaming replication / managed HA) and VM-level restart/snapshot. Active-active API needs the code changes above. Availability target **[TBC]**. |
| Disaster recovery | RTO/RPO not agreed [Confirmed open item]. Minimum: daily DB + file backups replicated to a second LGC site/zone, documented and tested restore, infrastructure re-creatable from Compose + images. |
| Monitoring | Readiness/liveness probes exist (`/actuator/health/readiness`, `/healthz`). No Prometheus metrics endpoint is enabled (only `health,info` exposed). Recommended: host/container metrics, uptime check on `/healthz`, alerts on backend health, DB disk, file-volume disk and failed outbound messages. |
| Logging | Spring Boot console logs and Nginx access/error logs (container stdout). No log shipping configured; use the shared logging service with restricted access. |

---

## 9. Consolidated Resource Table

All values are **per instance**. Storage = system disk + data disk. **[Estimate]** unless noted.

| Component | Environment | VM Count | Min vCPU | Recommended vCPU | Min RAM (GB) | Recommended RAM (GB) | Storage (GB) | Shared/Dedicated | Justification |
|---|---|---|---|---|---|---|---|---|---|
| App VM (Nginx + Spring Boot API + ClamAV) | Production | 1 | 2 | 4 | 4 | 8 | 40 SSD + 100 encrypted data (min 50) | Dedicated | Sensitive HR/payroll data and file uploads on local volume; JVM + report generation; ClamAV ~2–3 GB (min RAM assumes ClamAV off or shared) |
| PostgreSQL 16 | Production | 1 (shared cluster) or 1 dedicated VM | 2 | 4 | 4 | 8 | 100 SSD encrypted (min 50) | Shared cluster, separate DB/role — or dedicated if policy requires | Standard PostgreSQL, no extensions; growth from attendance events and append-only audit log |
| App VM (all app containers) | UAT / Staging | 1 | 2 | 2 | 4 | 6 | 40 SSD + 30 data | Dedicated | UAT, pen-test, performance test (scale up temporarily for perf test) |
| PostgreSQL 16 | UAT / Staging | 0 (DB on shared non-prod cluster) | shared | shared | 2 | 4 | 30 | Shared | Trial migration data, test datasets |
| Dev/integration VM (app + DB containers) | Development | 1 (optional) | 2 | 2 | 4 | 4 | 40 SSD | Dedicated (or shared dev host) | Integration testing; developers otherwise run locally |

### Totals per environment (HRMS share)

| Environment | VMs | Min vCPU | Rec vCPU | Min RAM (GB) | Rec RAM (GB) | Storage (GB) |
|---|---|---|---|---|---|---|
| Production — DB on shared cluster | 1 VM + 1 DB | 4 | 8 | 8 | 16 | 240 (min 140) |
| Production — dedicated DB VM | 2 | 4 | 8 | 8 | 16 | 240 (min 140) + 40 OS disk for DB VM |
| UAT / Staging | 1 VM + shared DB | 2 + DB share | 2 + DB share | 6 | 10 | 100 |
| Development | 1 (optional) | 2 | 2 | 4 | 4 | 40 |
| **All environments (DB on shared clusters)** | **3 VMs** | **8** | **12** | **18** | **30** | **380** |

Backup storage is additional: plan roughly 2–3× production data size (~250–700 GB) depending on the retention period
agreed [Estimate].

If ClamAV is provided as a shared tenant service, production recommended RAM for the app VM can drop to 6 GB.

---

## 10. Assumptions and Outstanding Requirements

### Confirmed from the codebase
- Three-tier containerised modular monolith: Nginx + Spring Boot 3.4.5/Java 21 + PostgreSQL 16, deployed with Docker Compose.
- Only Nginx publishes ports (80/443); API (8081), DB (5432) and ClamAV (3310) are internal.
- Local filesystem file storage; no cache; no message broker; scheduled jobs in-process; Flyway migrations at start-up.
- Local password + OTP + JWT authentication; SSO not implemented.
- Outbound dependencies: SMTP relay (port 587 default), SMS HTTP gateway, ClamAV signature updates.
- No CI/CD pipeline, no Kubernetes manifests, no metrics endpoint.

### Estimates (not facts)
- All vCPU/RAM/storage sizes, DB growth, file-volume size, backup storage.

### Information needed from CIABOC / developers
1. Number of users (total employees and HR/finance/management users) and expected concurrent users.
2. Internet-facing or internal-only access; whether `/api/public/*` verification must be reachable externally.
3. SSO/IAM product for INT-01 (LGC Keycloak, Entra ID, other) and timeline — required before go-live.
4. Approved SMTP relay and SMS gateway (host, port, protocol, egress IPs to allow-list).
5. Attendance device model, export format and network path to the API (INT-04).
6. Expected volume of digitized personal files (pages/files per employee) — drives file storage.
7. Record-retention periods (NFR-RET-01) — drives DB, file and backup growth.
8. Availability target, RTO and RPO.
9. Whether LGC policy allows CIABOC data on a shared PostgreSQL cluster.
10. Production FQDN and certificate issuer.
11. Who operates the system (CIABOC ICT, vendor, LGC managed service) and the access model for them.

### Deployment blockers and dependencies
- **SSO/IAM integration (INT-01)** not built; go-live depends on it per the project plan (or an accepted decision to go live with local password + OTP).
- **SMTP relay required**: without it OTP codes are only logged ("SIMULATED"), so nobody can sign in under the `prod` profile.
- **Issued TLS certificate** for the production FQDN.
- **Secrets** must be set via environment (DB password, JWT secret, bootstrap admin); development fallback defaults in `application.yml` should be removed before production.
- **CI/CD pipeline and image registry** to be set up.
- **Encrypted volumes**, backups and a tested restore; DR plan with agreed RTO/RPO.
- **DPIA, threat model, penetration test, performance test** — listed as go-live activities, not yet done.
- **Legacy data migration** (cleansing, trial loads, reconciliation sign-off) needs the UAT environment.
- Unicode report font (Sinhala/Tamil) must be added for PDF exports (project plan item).
- Horizontal scaling/HA of the API would require code changes (distributed job lock, shared file storage).
