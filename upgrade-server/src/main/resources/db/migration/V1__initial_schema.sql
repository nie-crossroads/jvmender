CREATE TABLE codeupgrade.project (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name            text NOT NULL CHECK (btrim(name) <> ''),
    repository_url  text NOT NULL CHECK (btrim(repository_url) <> ''),
    default_branch  text NOT NULL DEFAULT 'main' CHECK (btrim(default_branch) <> ''),
    scan_enabled    boolean NOT NULL DEFAULT false,
    policy          jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(policy) = 'object'),
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (repository_url, default_branch)
);

-- A single commit can produce different inventories for different profiles or runtimes.
CREATE TABLE codeupgrade.inventory (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    project_id      bigint NOT NULL REFERENCES codeupgrade.project(id),
    commit_sha      text NOT NULL CHECK (commit_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    build_profile   text NOT NULL DEFAULT '',
    build_tool      text NOT NULL CHECK (build_tool IN ('maven', 'gradle')),
    java_runtime    jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(java_runtime) = 'object'),
    sbom_ref        text,
    captured_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, id)
);
CREATE INDEX inventory_latest ON codeupgrade.inventory (project_id, build_profile, captured_at DESC);

CREATE TABLE codeupgrade.component (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    inventory_id    bigint NOT NULL REFERENCES codeupgrade.inventory(id),
    module_path     text NOT NULL DEFAULT '.',
    purl            text NOT NULL CHECK (purl LIKE 'pkg:%'),
    version         text NOT NULL CHECK (btrim(version) <> ''),
    scope           text NOT NULL,
    is_direct       boolean NOT NULL,
    managed_by      text,
    paths           jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(paths) = 'array'),
    UNIQUE (inventory_id, module_path, scope, purl, version),
    UNIQUE (inventory_id, id)
);
CREATE INDEX component_lookup ON codeupgrade.component (purl, version);

CREATE TABLE codeupgrade.feed_state (
    source          text PRIMARY KEY,
    sync_cursor     text,
    last_attempt_at timestamptz,
    last_success_at timestamptz,
    last_error      text
);

CREATE TABLE codeupgrade.advisory (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    source          text NOT NULL REFERENCES codeupgrade.feed_state(source),
    external_id     text NOT NULL,
    aliases         text[] NOT NULL DEFAULT '{}',
    summary         text NOT NULL,
    severity        text,
    details         jsonb NOT NULL DEFAULT '{}',
    modified_at     timestamptz NOT NULL,
    withdrawn_at    timestamptz,
    UNIQUE (source, external_id)
);
CREATE INDEX advisory_aliases ON codeupgrade.advisory USING gin (aliases);

CREATE TABLE codeupgrade.finding (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    inventory_id    bigint NOT NULL,
    component_id    bigint NOT NULL,
    advisory_id     bigint NOT NULL REFERENCES codeupgrade.advisory(id),
    fixed_version   text,
    status          text NOT NULL DEFAULT 'open'
                    CHECK (status IN ('open', 'review', 'fixed', 'dismissed', 'withdrawn')),
    detected_at     timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (inventory_id, component_id) REFERENCES codeupgrade.component(inventory_id, id),
    UNIQUE (component_id, advisory_id),
    UNIQUE (inventory_id, id)
);
CREATE INDEX finding_by_advisory ON codeupgrade.finding (advisory_id, status);

CREATE TABLE codeupgrade.upgrade_job (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    project_id      bigint NOT NULL REFERENCES codeupgrade.project(id),
    inventory_id    bigint,
    target_branch   text NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('target', 'security', 'inventory')),
    dedup_key       text NOT NULL CHECK (btrim(dedup_key) <> ''),
    status          text NOT NULL DEFAULT 'queued' CHECK (status IN
                    ('queued','running','review','verified','pr_open','completed','failed','cancelled')),
    request         jsonb NOT NULL CHECK (jsonb_typeof(request) = 'object'),
    plan            jsonb,
    validation      jsonb,
    patch_ref       text,
    pr_url          text,
    lease_holder    text,
    lease_until     timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    finished_at     timestamptz,
    FOREIGN KEY (project_id, inventory_id) REFERENCES codeupgrade.inventory(project_id, id),
    UNIQUE (inventory_id, id),
    CHECK (kind <> 'security' OR inventory_id IS NOT NULL),
    CHECK ((lease_holder IS NULL) = (lease_until IS NULL)),
    CHECK (finished_at IS NULL OR finished_at >= created_at)
);
CREATE UNIQUE INDEX job_active_dedup ON codeupgrade.upgrade_job (project_id, target_branch, dedup_key)
    WHERE status IN ('queued','running','review','verified','pr_open');
CREATE INDEX job_queue ON codeupgrade.upgrade_job (status, lease_until, created_at);

-- A single change to a BOM can resolve several findings from the same inventory.
CREATE TABLE codeupgrade.job_finding (
    inventory_id    bigint NOT NULL,
    job_id          bigint NOT NULL,
    finding_id      bigint NOT NULL,
    PRIMARY KEY (job_id, finding_id),
    FOREIGN KEY (inventory_id, job_id) REFERENCES codeupgrade.upgrade_job(inventory_id, id),
    FOREIGN KEY (inventory_id, finding_id) REFERENCES codeupgrade.finding(inventory_id, id)
);
CREATE INDEX job_finding_reverse ON codeupgrade.job_finding (finding_id);

CREATE TABLE codeupgrade.job_event (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_id          bigint NOT NULL REFERENCES codeupgrade.upgrade_job(id),
    stage           text NOT NULL,
    message         text NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX job_event_history ON codeupgrade.job_event (job_id, id);

COMMENT ON TABLE codeupgrade.project IS 'Repository registration. Never include credentials in URLs or policy.';
COMMENT ON TABLE codeupgrade.inventory IS 'Dependency and runtime snapshot for one build configuration.';
COMMENT ON TABLE codeupgrade.job_event IS 'Sanitized job history. Do not log credentials or raw environment variables.';
