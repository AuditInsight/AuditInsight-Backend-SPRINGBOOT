-- Activity history for guest signing: a member withdrawing a request, and a guest opening their signing link.

-- Drop the existing event type check whatever name Postgres gave it.
DO $$
DECLARE c RECORD;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint
             WHERE conrelid = 'evidence_audit_events'::regclass AND contype = 'c'
               AND pg_get_constraintdef(oid) LIKE '%event_type%'
    LOOP
        EXECUTE format('ALTER TABLE evidence_audit_events DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE evidence_audit_events ADD CONSTRAINT evidence_audit_events_event_type_check CHECK (event_type IN (
    'DOCUMENT_UPLOADED', 'SIGNATURE_REQUESTED', 'SIGNATURE_DECLINED', 'SIGNED',
    'VERSION_STORED', 'SIGNED_COPY_ACCESSED', 'ORIGINAL_ACCESSED', 'VERIFICATION',
    'SIGNATURE_REQUEST_CANCELLED', 'GUEST_LINK_OPENED'));
