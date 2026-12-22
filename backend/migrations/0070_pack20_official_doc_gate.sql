-- Pack 20A: Official Syllabus Gatekeeper metadata & quarantine columns
-- Forward-only on existing official_documents table (do NOT alter CHECK constraints).
-- Existing rows automatically default to doc_type = 'unchecked' and are quarantined from Vault reuse.

ALTER TABLE official_documents ADD COLUMN doc_type TEXT NOT NULL DEFAULT 'unchecked';
ALTER TABLE official_documents ADD COLUMN verify_json TEXT NOT NULL DEFAULT '';
ALTER TABLE official_documents ADD COLUMN verifier_version TEXT NOT NULL DEFAULT '';
ALTER TABLE official_documents ADD COLUMN approved_at INTEGER;
ALTER TABLE official_documents ADD COLUMN revoked_at INTEGER;
ALTER TABLE official_documents ADD COLUMN revoke_reason TEXT NOT NULL DEFAULT '';

CREATE INDEX IF NOT EXISTS idx_official_documents_gate_status
  ON official_documents(doc_type, revoked_at, approved_at);
