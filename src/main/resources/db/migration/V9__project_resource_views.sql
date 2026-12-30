ALTER TABLE knowledge_libraries ADD COLUMN chunk_size INTEGER NOT NULL DEFAULT 760;
ALTER TABLE knowledge_libraries ADD COLUMN chunk_overlap INTEGER NOT NULL DEFAULT 80;
ALTER TABLE knowledge_documents ADD COLUMN rag_enabled INTEGER NOT NULL DEFAULT 1;
ALTER TABLE knowledge_documents ADD COLUMN wiki_enabled INTEGER NOT NULL DEFAULT 0;

CREATE TABLE project_builtin_skill_settings (
    project_id TEXT NOT NULL REFERENCES projects(id),
    skill_id TEXT NOT NULL,
    enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),
    PRIMARY KEY(project_id, skill_id)
);
