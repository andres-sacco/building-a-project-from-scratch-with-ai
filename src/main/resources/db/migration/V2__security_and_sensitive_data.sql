-- =============================================================================
-- V2 - Security remediation.
--
-- Three changes, each one closes a threat of the STRIDE model
-- (docs/security/threat-model.md):
--
--   T-16  the idempotency key stops being global and becomes per user
--   T-06  the document stops being a global natural key of the passenger
--   T-11  the append-only audit log is introduced
--
-- None of them destroys data: the migration can be applied to a database with
-- live reservations.
-- =============================================================================

-- =============================================
-- T-16: The idempotency key is scoped to the user
--
-- The key is a UUID the client sends in a header, and a header ends up in the
-- access logs of any proxy along the way. With the global UNIQUE, whoever got
-- hold of a used key recovered its owner's full reservation (including the
-- passengers' documents) by resending it in a creation request.
--
-- With uniqueness per (user, key), a leaked key is useless from another
-- identity: for that identity it is a new key, and the creation it triggers is
-- its own. The guarantee that a retry does not duplicate still comes from the
-- database.
-- =============================================
ALTER TABLE reservation DROP CONSTRAINT uq_reservation_idempotency_key;

ALTER TABLE reservation
    ADD CONSTRAINT uq_reservation_user_idempotency_key UNIQUE (user_id, idempotency_key);

COMMENT ON CONSTRAINT uq_reservation_user_idempotency_key ON reservation IS
    'Two attempts by the same user with the same key produce a single reservation. Scoped to the user on purpose: a leaked key is useless from another identity.';

-- =============================================
-- T-06: The document stops being a global natural key
--
-- With UNIQUE (document_number), creation reused the existing row and the response
-- returned the STORED data: by sending someone else's document, the 201
-- answered with the real first name, last name and birth date of its owner.
-- Conversely, registering a document with fake data first imposed that data on
-- the legitimate reservation that came afterwards.
--
-- Deduplication across reservations was a storage optimization; the oracle it
-- enabled was not. The passenger now belongs to the reservation: more rows are
-- written and the trust boundary is not crossed.
-- =============================================
ALTER TABLE passenger DROP CONSTRAINT uq_passenger_document;

-- =============================================
-- T-21: The document is stored encrypted
--
-- A dump of 'passenger' was a dump of plain-text PII, and the backup inherited
-- the problem. The value becomes 'v1:' + Base64(IV || AES-256-GCM), which does
-- not fit in 50 characters.
--
-- Existing rows are not rewritten: PiiCipher recognizes a value without the
-- prefix as predating the change and returns it as is. Converting them here
-- would force putting the key in the migration, which is exactly where it must
-- not be.
-- =============================================
ALTER TABLE passenger ALTER COLUMN document_number TYPE VARCHAR(512);

COMMENT ON COLUMN passenger.document_number IS
    'Encrypted with AES-256-GCM (see PiiCipher). Neither searchable nor deduplicable on purpose: the encryption is not deterministic. Rows older than V2 may be in plain text.';

-- =============================================
-- T-11: Audit log
--
-- 'reservation' stores updated_at but not the actor, so in a dispute with
-- a passenger or an airline there was no way to prove who cancelled. This
-- table is written in the same transaction as the change: there is no window
-- in which the change stays and the record is lost.
--
-- It stores no passenger data. It proves who touched what, it does not repeat
-- the content: if it did, it would be a second copy of the PII with its own
-- retention policy.
-- =============================================
CREATE TABLE audit_log (
    id             BIGSERIAL    NOT NULL,
    recorded_at          TIMESTAMP    NOT NULL,
    action         VARCHAR(40)  NOT NULL,
    outcome      VARCHAR(10)  NOT NULL,
    actor          VARCHAR(150) NOT NULL,
    resource_type   VARCHAR(30)  NOT NULL,
    resource_id     VARCHAR(50)  NOT NULL,
    resource_version INTEGER,
    correlation_id VARCHAR(64),
    client_ip      VARCHAR(45),

    CONSTRAINT pk_audit_log        PRIMARY KEY (id),
    CONSTRAINT ck_audit_log_outcome CHECK (outcome IN ('ALLOWED', 'DENIED'))
);

COMMENT ON TABLE audit_log IS
    'Append-only log of the sensitive operations. Successful reads are not logged: they would be one row per GET and the same PII retention problem that is being contained.';

-- The two queries run against this table: "everything that happened to this
-- reservation" in a dispute, and "everything this actor did" in an incident.
CREATE INDEX idx_audit_log_resource ON audit_log (resource_type, resource_id, recorded_at DESC);
CREATE INDEX idx_audit_log_actor   ON audit_log (actor, recorded_at DESC);

-- Really append-only, not by convention.
--
-- An audit log the application can modify proves nothing: whoever compromises
-- the application erases their trace. The trigger prevents it in the database,
-- so a DROP TRIGGER (which is DDL, and stays in the engine logs) is needed to
-- be able to touch a line.
--
-- The retention purge, when it exists, will be done by dropping the trigger
-- explicitly in a migration, which is how a decision of that size has to look.
CREATE OR REPLACE FUNCTION audit_log_insert_only() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'The audit_log table is append-only: % is not allowed', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_log_append_only
    BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION audit_log_insert_only();
