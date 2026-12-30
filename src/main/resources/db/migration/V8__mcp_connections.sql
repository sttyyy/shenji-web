ALTER TABLE capability_connectors ADD COLUMN tool_mask TEXT;

CREATE TABLE mcp_connection_events (
    seq INTEGER PRIMARY KEY,
    connector_id TEXT NOT NULL REFERENCES capability_connectors(id),
    revision INTEGER NOT NULL,
    operation TEXT NOT NULL,
    subject TEXT,
    ok INTEGER NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX idx_mcp_connection_events ON mcp_connection_events(connector_id, seq DESC);
