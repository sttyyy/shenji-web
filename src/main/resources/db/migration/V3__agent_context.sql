ALTER TABLE runs ADD COLUMN parent_run_id TEXT REFERENCES runs(id);
ALTER TABLE runs ADD COLUMN skill_id TEXT;
ALTER TABLE runs ADD COLUMN skill_version TEXT;
