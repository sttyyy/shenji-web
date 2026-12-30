ALTER TABLE knowledge_documents ADD COLUMN retrieval_k INTEGER NOT NULL DEFAULT 20;
ALTER TABLE knowledge_documents ADD COLUMN retrieval_p REAL NOT NULL DEFAULT 1.0;
ALTER TABLE knowledge_documents ADD COLUMN split_strategy TEXT NOT NULL DEFAULT 'library';
ALTER TABLE knowledge_documents ADD COLUMN split_size INTEGER;
ALTER TABLE knowledge_documents ADD COLUMN split_overlap INTEGER;
