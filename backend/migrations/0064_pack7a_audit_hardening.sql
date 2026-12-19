-- Pack 7A: Append-only audit log hardening & composite cursor pagination index
-- Additive & idempotent on fresh and existing production D1 databases.

CREATE INDEX IF NOT EXISTS idx_admin_audit_log_timestamp_id
  ON admin_audit_log (timestamp DESC, id DESC);

CREATE TRIGGER IF NOT EXISTS trg_admin_audit_log_no_update
BEFORE UPDATE ON admin_audit_log
BEGIN
  SELECT RAISE(ABORT, 'admin_audit_log is append-only');
END;

CREATE TRIGGER IF NOT EXISTS trg_admin_audit_log_no_delete
BEFORE DELETE ON admin_audit_log
BEGIN
  SELECT RAISE(ABORT, 'admin_audit_log is append-only');
END;
