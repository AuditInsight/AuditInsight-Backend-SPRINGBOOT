-- Signature requests to people outside the organisation (guest signers).
-- A guest has no AuditInsight account: the request is addressed to an email address and the guest opens it through
-- a private link. Only a SHA-256 hash of the link's token is stored, so a database leak does not expose live links.
-- Member requests are unchanged: they keep requested_user_id and have no guest columns.

ALTER TABLE signature_requests ALTER COLUMN requested_user_id DROP NOT NULL;

ALTER TABLE signature_requests
    ADD COLUMN guest_email      VARCHAR(255),
    ADD COLUMN guest_token_hash CHAR(64),
    ADD COLUMN expires_at       TIMESTAMP;

-- Every request is addressed either to a member account or to a guest email (with its link), never both.
ALTER TABLE signature_requests ADD CONSTRAINT chk_signature_request_target CHECK (
    (requested_user_id IS NOT NULL AND guest_email IS NULL AND guest_token_hash IS NULL)
    OR (requested_user_id IS NULL AND guest_email IS NOT NULL AND guest_token_hash IS NOT NULL
        AND expires_at IS NOT NULL)
);

CREATE UNIQUE INDEX uq_signature_requests_guest_token ON signature_requests (guest_token_hash)
    WHERE guest_token_hash IS NOT NULL;

-- One open request per guest email and document, like members.
CREATE UNIQUE INDEX uq_pending_guest_signature_request
    ON signature_requests (evidence_id, lower(guest_email)) WHERE status = 'PENDING' AND guest_email IS NOT NULL;
