-- DevFlow control plane schema: identity, teams, projects, environments, provisioning, workflows, audit and cost

CREATE TABLE users (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    subject         TEXT NOT NULL UNIQUE,
    email           TEXT NOT NULL,
    display_name    TEXT,
    platform_admin  BOOLEAN NOT NULL DEFAULT FALSE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX users_email_uq ON users (lower(email));

CREATE TABLE teams (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    slug           TEXT NOT NULL UNIQUE CHECK (slug ~ '^[a-z][a-z0-9-]{1,38}[a-z0-9]$'),
    name           TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
    project_quota  INTEGER NOT NULL DEFAULT 10 CHECK (project_quota BETWEEN 1 AND 1000),
    created_by     UUID NOT NULL REFERENCES users (id),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE team_members (
    team_id   UUID NOT NULL REFERENCES teams (id),
    user_id   UUID NOT NULL REFERENCES users (id),
    role      TEXT NOT NULL CHECK (role IN ('OWNER', 'MAINTAINER', 'DEVELOPER', 'VIEWER')),
    added_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (team_id, user_id)
);
CREATE INDEX team_members_user_idx ON team_members (user_id);

CREATE TABLE projects (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    team_id          UUID NOT NULL REFERENCES teams (id),
    name             TEXT NOT NULL CHECK (name ~ '^[a-z][a-z0-9-]{1,38}[a-z0-9]$'),
    runtime          TEXT NOT NULL CHECK (runtime IN ('spring-boot', 'nodejs', 'python', 'go')),
    database_engine  TEXT NOT NULL CHECK (database_engine IN ('postgresql', 'redis', 'mongodb', 'none')),
    created_by       UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (team_id, name)
);

CREATE TABLE environments (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id       UUID NOT NULL REFERENCES projects (id),
    name             TEXT NOT NULL CHECK (name IN ('development', 'staging', 'production')),
    cloud            TEXT NOT NULL CHECK (cloud IN ('aws', 'azure')),
    region           TEXT NOT NULL,
    cpu_millicores   INTEGER NOT NULL CHECK (cpu_millicores BETWEEN 100 AND 8000),
    memory_mib       INTEGER NOT NULL CHECK (memory_mib BETWEEN 128 AND 16384),
    status           TEXT NOT NULL CHECK (status IN ('REQUESTED', 'PROVISIONING', 'AWAITING_APPROVAL', 'READY', 'FAILED', 'DESTROYED')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (project_id, name)
);

CREATE TABLE terraform_workspaces (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    environment_id  UUID NOT NULL UNIQUE REFERENCES environments (id),
    name            TEXT NOT NULL UNIQUE,
    state_backend   TEXT NOT NULL DEFAULT 's3' CHECK (state_backend IN ('s3', 'azurerm')),
    state_key       TEXT NOT NULL UNIQUE,
    lock_owner      TEXT,
    locked_at       TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((lock_owner IS NULL) = (locked_at IS NULL))
);

CREATE TABLE workflows (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    type             TEXT NOT NULL CHECK (type IN ('PROVISION_ENVIRONMENT', 'DEPLOY', 'DESTROY_ENVIRONMENT', 'DRIFT_CHECK')),
    status           TEXT NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'AWAITING_APPROVAL', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    team_id          UUID NOT NULL REFERENCES teams (id),
    project_id       UUID NOT NULL REFERENCES projects (id),
    environment_id   UUID REFERENCES environments (id),
    requested_by     UUID NOT NULL REFERENCES users (id),
    idempotency_key  TEXT NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 255),
    request_hash     TEXT NOT NULL,
    attempts         INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_error       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (requested_by, idempotency_key)
);
CREATE INDEX workflows_status_idx ON workflows (status, created_at);
CREATE INDEX workflows_project_idx ON workflows (project_id, created_at DESC);

CREATE TABLE provisioning_jobs (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_id        UUID NOT NULL UNIQUE REFERENCES workflows (id),
    workspace_id       UUID NOT NULL REFERENCES terraform_workspaces (id),
    status             TEXT NOT NULL CHECK (status IN ('QUEUED', 'PLANNING', 'AWAITING_APPROVAL', 'APPLYING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    requires_approval  BOOLEAN NOT NULL,
    approved_by        UUID REFERENCES users (id),
    approved_at        TIMESTAMPTZ,
    plan_summary       TEXT,
    error              TEXT,
    attempts           INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((approved_by IS NULL) = (approved_at IS NULL))
);
-- At most one active job per Terraform workspace, so two jobs can never modify the same infrastructure
CREATE UNIQUE INDEX provisioning_jobs_one_active_per_workspace
    ON provisioning_jobs (workspace_id) WHERE status IN ('QUEUED', 'PLANNING', 'AWAITING_APPROVAL', 'APPLYING');
CREATE INDEX provisioning_jobs_queue_idx ON provisioning_jobs (status, created_at);

CREATE TABLE infrastructure_resources (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    environment_id     UUID NOT NULL REFERENCES environments (id),
    workspace_id       UUID NOT NULL REFERENCES terraform_workspaces (id),
    terraform_address  TEXT NOT NULL,
    resource_type      TEXT NOT NULL,
    provider_id        TEXT,
    status             TEXT NOT NULL CHECK (status IN ('ACTIVE', 'DRIFTED', 'DESTROYED')),
    attributes         JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, terraform_address)
);

CREATE TABLE deployment_history (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    environment_id     UUID NOT NULL REFERENCES environments (id),
    workflow_id        UUID REFERENCES workflows (id),
    version            TEXT NOT NULL,
    image              TEXT NOT NULL,
    strategy           TEXT NOT NULL CHECK (strategy IN ('ROLLING', 'BLUE_GREEN', 'CANARY')),
    status             TEXT NOT NULL CHECK (status IN ('PENDING', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED', 'ROLLED_BACK')),
    rolled_back_from   UUID REFERENCES deployment_history (id),
    failure_reason     TEXT,
    deployed_by        UUID NOT NULL REFERENCES users (id),
    started_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at        TIMESTAMPTZ
);
CREATE INDEX deployment_history_env_idx ON deployment_history (environment_id, started_at DESC);

-- References to secrets held in AWS Secrets Manager or Azure Key Vault; secret values are never stored here
CREATE TABLE secrets_metadata (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    environment_id   UUID NOT NULL REFERENCES environments (id),
    name             TEXT NOT NULL CHECK (name ~ '^[A-Z][A-Z0-9_]{0,127}$'),
    provider         TEXT NOT NULL CHECK (provider IN ('AWS_SECRETS_MANAGER', 'AZURE_KEY_VAULT')),
    external_ref     TEXT NOT NULL,
    version          TEXT,
    rotation_days    INTEGER CHECK (rotation_days BETWEEN 1 AND 365),
    last_rotated_at  TIMESTAMPTZ,
    created_by       UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (environment_id, name)
);

CREATE TABLE audit_logs (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    actor_id     UUID REFERENCES users (id),
    team_id      UUID REFERENCES teams (id),
    action       TEXT NOT NULL,
    target_type  TEXT NOT NULL,
    target_id    TEXT NOT NULL,
    details      JSONB NOT NULL DEFAULT '{}'::jsonb
);
CREATE INDEX audit_logs_team_idx ON audit_logs (team_id, occurred_at DESC);

CREATE TABLE cost_records (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    team_id         UUID NOT NULL REFERENCES teams (id),
    project_id      UUID REFERENCES projects (id),
    environment_id  UUID REFERENCES environments (id),
    resource_id     UUID REFERENCES infrastructure_resources (id),
    period_start    DATE NOT NULL,
    period_end      DATE NOT NULL,
    amount_minor    BIGINT NOT NULL CHECK (amount_minor >= 0),
    currency        CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    source          TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (period_end >= period_start)
);
CREATE INDEX cost_records_team_period_idx ON cost_records (team_id, period_start);

-- The audit trail is immutable: rows can be inserted but never changed or removed
CREATE FUNCTION reject_audit_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_logs is append-only';
END;
$$;

CREATE TRIGGER audit_logs_append_only
    BEFORE UPDATE OR DELETE ON audit_logs
    FOR EACH ROW EXECUTE FUNCTION reject_audit_mutation();
