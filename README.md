# DevFlow: a self-service Internal Developer Platform

![CI](https://github.com/Lanrewadge/devflow/actions/workflows/ci.yml/badge.svg)
![Java](https://img.shields.io/badge/Java%2025-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot%204-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL%2017-4169E1?logo=postgresql&logoColor=white)
![Keycloak](https://img.shields.io/badge/OIDC-Keycloak-4D4D4D?logo=keycloak&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-2496ED?logo=docker&logoColor=white)

DevFlow lets developers request infrastructure themselves instead of raising tickets with a DevOps team. A developer registers a service, asks for a `staging` environment on AWS, and gets back a workflow ID to follow. The platform then provisions the environment with Terraform and deploys the service to Kubernetes.

The control plane is a **modular monolith** written in **Java 25 and Spring Boot 4**. The slow, risky work (Terraform runs and deployments) will run in separate worker services. This repository contains **Phase 1, the platform foundation.**

## Architecture

DevFlow follows the five-plane layout of an Internal Developer Platform on AWS. DevFlow itself is the **platform orchestrator** in the middle, and it's built here from scratch rather than bought. Solid boxes are built and tested. Dashed boxes are planned for later phases.

```mermaid
flowchart TB
  subgraph DCP[Developer control plane]
    direction LR
    DEV[Developer / CLI]
    UI[DevFlow dashboard: Next.js]
    subgraph GIT[GitHub]
      direction LR
      APP[App source + score.yaml]
      PLAT[Platform source: Terraform modules]
    end
  end

  subgraph IDP[Integration and delivery plane]
    direction LR
    CI[GitHub Actions]
    ECR[Amazon ECR]
    ORC{"DevFlow orchestrator<br/>API, RBAC, workflows, audit"}
    PG[(PostgreSQL 17)]
    Q[Amazon SQS job queue + DLQ]
    TW[Terraform worker]
    DW[Deployment worker]
    TP[Temporal]
    ARGO[Argo CD]
  end

  subgraph RP[Resource plane]
    direction LR
    EKS[Amazon EKS]
    RDS[(Amazon RDS PostgreSQL)]
    R53[Route 53]
    S3[(S3 Terraform state)]
  end

  subgraph MON[Monitoring and logging plane]
    direction LR
    OBS[Prometheus, Grafana, OpenTelemetry, Loki]
  end

  subgraph SEC[Security plane]
    direction LR
    KC[Keycloak OIDC]
    VAULT[HCP Vault]
  end

  DEV -- OIDC token --> ORC
  UI -.-> ORC
  APP -.-> CI
  CI -. push image .-> ECR
  ECR -.-> ORC
  ORC --- PG
  ORC -- validates JWT --> KC
  ORC -. jobs .-> Q
  Q -.-> TW
  Q -.-> DW
  ORC -.-> TP
  PLAT -.-> TW
  TW -. terraform apply .-> EKS
  TW -.-> RDS
  TW -.-> R53
  TW -. state + lock .-> S3
  DW -. Score to Helm .-> ARGO
  ARGO -.-> EKS
  ORC -. dynamic credentials .-> VAULT
  EKS -. metrics, traces, logs .-> OBS

  classDef user fill:#455A64,stroke:#263238,color:#fff
  classDef app fill:#00C853,stroke:#00843a,color:#fff
  classDef data fill:#FF9800,stroke:#b36b00,color:#fff
  classDef sec fill:#E53935,stroke:#8e1c1a,color:#fff
  classDef appPlanned fill:#c8f5d9,stroke:#00843a,stroke-dasharray:5 5,color:#0b3d20
  classDef iacPlanned fill:#e2d3f4,stroke:#7B42BC,stroke-dasharray:5 5,color:#2d1050
  classDef dataPlanned fill:#ffe0b2,stroke:#b36b00,stroke-dasharray:5 5,color:#4a2c00
  classDef secPlanned fill:#ffcdd2,stroke:#8e1c1a,stroke-dasharray:5 5,color:#4a0e0d
  classDef cloudPlanned fill:#fff59d,stroke:#a68b00,stroke-dasharray:5 5,color:#3d3300
  classDef ciPlanned fill:#cfe4ff,stroke:#0b4fa8,stroke-dasharray:5 5,color:#08306b
  class DEV user
  class ORC app
  class PG data
  class KC sec
  class UI,DW,ARGO,OBS appPlanned
  class APP,CI,ECR,Q,TP ciPlanned
  class PLAT,TW iacPlanned
  class EKS,R53 cloudPlanned
  class RDS,S3 dataPlanned
  class VAULT secPlanned
  style DCP fill:#eceff1,stroke:#90a4ae
  style IDP fill:#e3f2fd,stroke:#64b5f6
  style RP fill:#fffde7,stroke:#fdd835
  style MON fill:#e8f5e9,stroke:#81c784
  style SEC fill:#ffebee,stroke:#e57373
  style GIT fill:#ffffff,stroke:#90a4ae
```

### Technology choices

| Area | Choice | Why |
|---|---|---|
| Orchestrator | Built in-house (Java 25, Spring Boot 4) | This is the product. Bought tools sit around it, not in place of it |
| Workload spec | **Score** (`score.yaml`) | An open CNCF standard, so developers describe workloads without learning Helm or Terraform |
| Platform state | **PostgreSQL** | Advisory locks, partial unique indexes and JSONB keep provisioning safe under concurrency |
| Job queue | **Amazon SQS** with a dead-letter queue | Managed, cheap, retries and DLQ built in. Kafka only if event streaming is needed later |
| Long-running workflows | **Temporal** | Durable retries, timeouts, cancellation and crash recovery |
| Registry and CD | **Amazon ECR**, **Argo CD** | GitOps deployments to EKS |
| Resources | **EKS**, **RDS PostgreSQL**, **Route 53**, S3 state | Compute, data, DNS and Terraform remote state |
| Identity | **Keycloak** (OIDC) | Standard tokens. Any OIDC provider works |
| Secrets | **HCP Vault** | Short-lived dynamic database credentials, rotation and audited access, on any cloud |
| Observability | **Prometheus, Grafana, OpenTelemetry, Loki** | Works the same on AWS and Azure, and is the standard for Kubernetes |

### Requesting an environment

The API never holds an HTTP request open while Terraform runs. It records the request, queues a job and returns `202 Accepted` straight away with a workflow ID to poll or stream.

```mermaid
sequenceDiagram
  autonumber
  participant D as Developer
  participant A as DevFlow API
  participant P as PostgreSQL
  participant Q as SQS job queue (Phase 2)
  participant W as Terraform worker (Phase 2)
  D->>A: POST /projects/{id}/environments + Idempotency-Key
  A->>A: Validate against the catalog, check role (production needs MAINTAINER)
  A->>P: Advisory lock on (user, key), replay if the key was seen
  A->>P: One transaction: environment, workspace, workflow, QUEUED job, audit log
  A-->>D: 202 Accepted, Location: /workflows/{id}
  D->>A: GET /workflows/{id}/events (Server-Sent Events)
  A-->>D: event: status PENDING
  A-)Q: Publish job (Phase 2)
  Q-)W: Deliver job, DLQ after repeated failures
  W->>P: Lock workspace, plan, wait for approval, apply
  A-->>D: event: status SUCCEEDED
```

## API, one style per service

Each module exposes the API style that fits what it does:

| Service | Endpoints | Style |
|---|---|---|
| 🪪 Identity | `GET /api/v1/me` | Users are created on first sign-in from the OIDC token (no passwords stored in DevFlow) |
| 👥 Teams | `POST /teams`, `GET /teams`, `GET /teams/{slug}`, `PATCH /teams/{slug}` | Resource CRUD. Quotas can only be changed by platform admins |
| 👥 Members | `PUT /teams/{slug}/members/{email}`, `DELETE …` | **Idempotent upsert**: sending the same `PUT` twice changes nothing |
| 📚 Catalog | `GET /catalog` | Read-only and **cacheable** (`ETag` / `If-None-Match` → `304`) |
| 📦 Projects | `POST /teams/{slug}/projects`, `GET /projects?team=&runtime=`, `GET /projects/{id}` | **Synchronous** registration: `201 Created` |
| 🏗️ Environments | `POST /projects/{id}/environments`, `GET /environments/{id}` | **Asynchronous** command: `202 Accepted` + workflow, needs an `Idempotency-Key` |
| 🔄 Workflows | `GET /workflows/{id}`, `GET /workflows/{id}/events` | Poll, or **stream** status with Server-Sent Events |
| 🧾 Audit | `GET /teams/{slug}/audit-logs?before=&limit=` | Read-only, **cursor-paginated**, append-only underneath |

All paths start with `/api/v1`. Errors use RFC 9457 `application/problem+json`.

```bash
curl -X POST http://127.0.0.1:8090/api/v1/projects/$PROJECT/environments \
  -H "Authorization: Bearer $TOKEN" -H 'Idempotency-Key: staging-2026-12-17' -H 'Content-Type: application/json' \
  -d '{"environment":"staging","cloud":"aws","region":"eu-west-2","resources":{"cpu":"1000m","memory":"2Gi"}}'
```

## Hard problems handled in Phase 1

- **Duplicate requests:** idempotency keys are stored with a SHA-256 hash of the normalised request, so `"cpu":"1"` and `"cpu":"1000m"` count as the same request. A retry replays the original workflow (`200`, `Idempotent-Replayed: true`). Reusing a key for a different request returns `409`.
- **Concurrent duplicates:** a PostgreSQL advisory lock on (user, key) makes parallel retries wait and replay instead of racing. A test fires 20 identical requests at once and gets exactly one `202` and nineteen `200`s.
- **Two jobs on the same infrastructure:** a partial unique index allows only **one active provisioning job per Terraform workspace**, enforced by the database itself.
- **Quota races:** a row lock on the team serialises project registration, so parallel requests can't overshoot the quota.
- **Team isolation:** outsiders get `404` (not `403`) for another team's teams, projects, environments and workflows, so names can't be discovered by probing.
- **Production guardrails:** only a `MAINTAINER` or `OWNER` can request production, and production jobs are marked `requiresApproval`.
- **Last owner protection:** a team can never lose its last owner.
- **Tamper-proof audit:** every change writes an audit row in the same transaction, and a database trigger blocks `UPDATE` and `DELETE` on `audit_logs`.
- **Secrets:** the `secrets_metadata` table only holds references, never values. Vault paths will be added with the Phase 4 migration.

The full schema is in [docs/database.md](docs/database.md), with 13 tables.

## Roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Spring Boot control plane, PostgreSQL schema, OIDC + RBAC, teams, projects, catalog, environment requests, workflows, audit, Docker Compose, CI | ✅ Built and tested |
| 2 | Terraform worker fed by SQS (with DLQ). AWS provisioning (LocalStack first) of VPC, EKS, RDS PostgreSQL and Route 53. S3 remote state with locking. Plan → approve → apply | 🔜 Next |
| 3 | Score workloads (`score.yaml`) turned into Helm releases, images in ECR, Argo CD GitOps, rolling, blue-green and canary releases, automatic rollback | Planned |
| 4 | Temporal workflows, HCP Vault dynamic credentials and rotation, drift detection, failure recovery | Planned |
| 5 | Prometheus, Grafana, OpenTelemetry, Loki, cost tracking, usage quotas, multi-tenancy, billing, Next.js dashboard | Planned |

## Run locally

You need Docker. Java 25 is only needed to run the tests outside Docker.

```bash
cd backend && ./mvnw verify && cd ..     # 11 integration tests against a real PostgreSQL 17
docker compose up -d --build --wait      # PostgreSQL + Keycloak + DevFlow on 127.0.0.1:8090
bash scripts/smoke-test.sh               # 28 end-to-end checks using real Keycloak tokens
docker compose down -v
```

Local Keycloak users (realm `devflow`, client `devflow-cli`). These passwords are for local development only:

| User | Password | Role in the smoke test |
|---|---|---|
| `alice` | `alice-local-only` | Team owner |
| `dave` | `dave-local-only` | Developer |
| `mallory` | `mallory-local-only` | Outsider |
| `admin` | `admin-local-only` | Platform admin (`devflow-admin` realm role) |

```bash
TOKEN=$(curl -s -d grant_type=password -d client_id=devflow-cli -d username=alice -d password=alice-local-only \
  http://localhost:8180/realms/devflow/protocol/openid-connect/token | jq -r .access_token)
```

## CI/CD

| File | Trigger | What it does |
|---|---|---|
| `.github/workflows/ci.yml` | PRs and pushes to `main` | `mvn verify` (Testcontainers), then the full Docker Compose stack with the smoke test |

## Status

- **Verified locally:** `mvn verify` (11 integration tests), and the Docker Compose stack with Keycloak 26.6, PostgreSQL 17 and DevFlow (28/28 smoke checks).
- **Not built yet:** nothing provisions real infrastructure yet. Environment requests are queued as `PENDING` workflows until the Phase 2 Terraform worker exists.

## Limitations

- The local Keycloak realm enables the password grant so scripts can get tokens. A real deployment would use the authorisation code flow with PKCE for the portal, and client credentials for automation.
- Production approval is recorded on the job (`requiresApproval`), but there's no approval endpoint until Phase 2, because approval happens after the Terraform plan.
- There's no frontend yet. The brief puts the dashboard after the provisioning engine.
