-- Signatures by guests (people outside the organisation). A guest signature has no signer_id; the signer is
-- identified by the email address the signing link was sent to and verified with a one-time code.
-- signer_email is also filled for member signatures from now on, so the signed copy shows what was true at signing.

ALTER TABLE evidence_signatures ALTER COLUMN signer_id DROP NOT NULL;
ALTER TABLE evidence_signatures ADD COLUMN signer_email VARCHAR(255);

ALTER TABLE evidence_signatures ADD CONSTRAINT chk_evidence_signature_signer
    CHECK (signer_id IS NOT NULL OR signer_email IS NOT NULL);

-- A guest signs a document once (members are already limited by uq_evidence_signer).
CREATE UNIQUE INDEX uq_evidence_guest_signer
    ON evidence_signatures (evidence_id, lower(signer_email)) WHERE signer_id IS NULL;
