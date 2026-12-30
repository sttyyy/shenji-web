CREATE TABLE workspace_entries (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES projects(id),
    path TEXT NOT NULL,
    path_key TEXT NOT NULL,
    directory INTEGER NOT NULL CHECK (directory IN (0, 1)),
    current_version_id TEXT,
    trash_id TEXT,
    updated_at TEXT NOT NULL,
    CHECK (directory = 0 OR current_version_id IS NULL)
);

CREATE UNIQUE INDEX workspace_active_path
    ON workspace_entries(project_id, path_key) WHERE trash_id IS NULL;

CREATE INDEX workspace_trash_lookup ON workspace_entries(project_id, trash_id);

CREATE TABLE workspace_versions (
    id TEXT PRIMARY KEY,
    file_id TEXT NOT NULL REFERENCES workspace_entries(id),
    version_number INTEGER NOT NULL CHECK (version_number > 0),
    path TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    size_bytes INTEGER NOT NULL CHECK (size_bytes >= 0),
    mime_type TEXT NOT NULL,
    created_at TEXT NOT NULL,
    source_run_id TEXT,
    UNIQUE(file_id, version_number)
);
