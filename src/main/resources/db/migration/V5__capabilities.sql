CREATE TABLE capability_assets (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES projects(id),
    kind TEXT NOT NULL CHECK (kind IN ('skill','agent')),
    asset_key TEXT NOT NULL,
    draft_json TEXT NOT NULL,
    draft_archive BLOB,
    revision INTEGER NOT NULL DEFAULT 1 CHECK (revision > 0),
    published_version INTEGER,
    enabled INTEGER NOT NULL DEFAULT 0 CHECK (enabled IN (0,1)),
    updated_at TEXT NOT NULL,
    UNIQUE (project_id, kind, asset_key),
    FOREIGN KEY (id, published_version) REFERENCES capability_versions(asset_id, version)
);

CREATE TABLE capability_versions (
    asset_id TEXT NOT NULL REFERENCES capability_assets(id) ON DELETE CASCADE,
    version INTEGER NOT NULL CHECK (version > 0),
    content_json TEXT NOT NULL,
    archive BLOB,
    created_at TEXT NOT NULL,
    PRIMARY KEY (asset_id, version)
);

CREATE TABLE capability_connectors (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES projects(id),
    name TEXT NOT NULL,
    protocol TEXT NOT NULL CHECK (protocol IN ('mcp','a2a','acp')),
    endpoint TEXT,
    profile TEXT,
    credential_env TEXT,
    approved INTEGER NOT NULL DEFAULT 0 CHECK (approved IN (0,1)),
    revision INTEGER NOT NULL DEFAULT 1 CHECK (revision > 0),
    updated_at TEXT NOT NULL,
    UNIQUE (project_id, name)
);
