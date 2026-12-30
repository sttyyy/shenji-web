CREATE TABLE workflows (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES projects(id),
    revision INTEGER NOT NULL,
    chat_version INTEGER,
    mcp_version INTEGER,
    source_hash TEXT,
    source_json BLOB,
    updated_at TEXT NOT NULL
);
CREATE INDEX idx_workflows_project ON workflows(project_id, updated_at DESC);

CREATE TABLE workflow_revisions (
    workflow_id TEXT NOT NULL REFERENCES workflows(id),
    revision INTEGER NOT NULL,
    definition_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY (workflow_id, revision)
);

CREATE TABLE workflow_versions (
    workflow_id TEXT NOT NULL REFERENCES workflows(id),
    version INTEGER NOT NULL,
    revision INTEGER NOT NULL,
    compiled_json TEXT NOT NULL,
    content_hash TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY (workflow_id, version),
    UNIQUE (workflow_id, revision),
    FOREIGN KEY (workflow_id, revision) REFERENCES workflow_revisions(workflow_id, revision)
);

CREATE TABLE workflow_settings (
    project_id TEXT PRIMARY KEY REFERENCES projects(id),
    enabled INTEGER NOT NULL DEFAULT 1,
    chat_enabled INTEGER NOT NULL DEFAULT 1,
    mcp_enabled INTEGER NOT NULL DEFAULT 0,
    token_hash TEXT UNIQUE,
    token_rotated_at TEXT
);

CREATE TABLE workflow_runs (
    run_id TEXT PRIMARY KEY REFERENCES runs(id),
    workflow_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    entrypoint TEXT NOT NULL CHECK(entrypoint IN ('canvas','chat','mcp')),
    FOREIGN KEY (workflow_id, version) REFERENCES workflow_versions(workflow_id, version)
);
CREATE INDEX idx_workflow_runs_history ON workflow_runs(workflow_id, version);

CREATE TABLE workflow_steps (
    run_id TEXT NOT NULL REFERENCES workflow_runs(run_id),
    address TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('running','completed','skipped','blocked','failed','cancelled')),
    input_json TEXT NOT NULL,
    output_json TEXT,
    reports_json TEXT,
    dispatched INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (run_id, address)
);

CREATE TABLE workflow_approvals (
    run_id TEXT NOT NULL REFERENCES workflow_runs(run_id),
    address TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('pending','approved','denied','expired','cancelled')),
    request_hash TEXT NOT NULL,
    created_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    decided_at TEXT,
    reason TEXT,
    PRIMARY KEY (run_id, address)
);
CREATE UNIQUE INDEX idx_workflow_pending_approval ON workflow_approvals(run_id) WHERE status = 'pending';
