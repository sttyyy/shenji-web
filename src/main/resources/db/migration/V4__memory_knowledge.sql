CREATE TABLE context_threads (
    project_id TEXT NOT NULL REFERENCES projects(id),
    thread_id TEXT NOT NULL,
    revision INTEGER NOT NULL DEFAULT 0,
    cleared_through INTEGER NOT NULL DEFAULT 0,
    summary_version INTEGER NOT NULL DEFAULT 0,
    active_summary_version INTEGER,
    PRIMARY KEY (project_id, thread_id)
);

CREATE TABLE context_turns (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id TEXT NOT NULL,
    thread_id TEXT NOT NULL,
    run_id TEXT NOT NULL,
    user_text TEXT NOT NULL,
    assistant_text TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE (project_id, thread_id, run_id),
    FOREIGN KEY (project_id, thread_id) REFERENCES context_threads(project_id, thread_id)
);

CREATE INDEX context_turn_order ON context_turns(project_id, thread_id, seq);

CREATE TABLE context_summaries (
    project_id TEXT NOT NULL,
    thread_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    from_seq INTEGER NOT NULL,
    through_seq INTEGER NOT NULL,
    text TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY (project_id, thread_id, version),
    FOREIGN KEY (project_id, thread_id) REFERENCES context_threads(project_id, thread_id)
);

CREATE TABLE memory_facts (
    id TEXT PRIMARY KEY,
    project_id TEXT REFERENCES projects(id),
    text TEXT NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    source_run_id TEXT,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX memory_user_text ON memory_facts(text) WHERE project_id IS NULL;
CREATE UNIQUE INDEX memory_project_text ON memory_facts(project_id, text) WHERE project_id IS NOT NULL;
CREATE INDEX memory_scope_time ON memory_facts(project_id, updated_at DESC);

CREATE TABLE knowledge_libraries (
    id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES projects(id),
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE (project_id, name)
);

CREATE TABLE knowledge_documents (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES knowledge_libraries(id) ON DELETE CASCADE,
    file_id TEXT NOT NULL REFERENCES workspace_entries(id),
    version_id TEXT NOT NULL REFERENCES workspace_versions(id),
    path TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    embedding_status TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE (library_id, version_id)
);

CREATE TABLE knowledge_chunks (
    document_id TEXT NOT NULL REFERENCES knowledge_documents(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    locator TEXT NOT NULL,
    text TEXT NOT NULL,
    embedding_key TEXT,
    embedding_json TEXT,
    PRIMARY KEY (document_id, position)
);

CREATE TABLE knowledge_selections (
    project_id TEXT NOT NULL REFERENCES projects(id),
    thread_id TEXT NOT NULL,
    library_id TEXT NOT NULL REFERENCES knowledge_libraries(id) ON DELETE CASCADE,
    PRIMARY KEY (project_id, thread_id, library_id)
);
