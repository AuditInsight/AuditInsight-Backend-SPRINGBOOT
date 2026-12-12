-- One-time signing codes for guests. A member's code belongs to their user account; a guest's code belongs to the
-- signature request whose link they opened.
ALTER TABLE signing_verifications ALTER COLUMN user_id DROP NOT NULL;
ALTER TABLE signing_verifications
    ADD COLUMN signature_request_id UUID REFERENCES signature_requests(id) ON DELETE CASCADE;

ALTER TABLE signing_verifications ADD CONSTRAINT chk_signing_verification_owner
    CHECK ((user_id IS NOT NULL) <> (signature_request_id IS NOT NULL));

CREATE INDEX idx_signing_verifications_request ON signing_verifications (signature_request_id, created_at DESC);
