-- Activity history for guest signing: a member withdrawing a request, and a guest opening their signing link.
ALTER TABLE evidence_audit_events DROP CONSTRAINT IF EXISTS evidence_audit_events_event_type_check;
ALTER TABLE evidence_audit_events ADD CONSTRAINT evidence_audit_events_event_type_check CHECK (event_type IN (
    'DOCUMENT_UPLOADED', 'SIGNATURE_REQUESTED', 'SIGNATURE_DECLINED', 'SIGNED',
    'VERSION_STORED', 'SIGNED_COPY_ACCESSED', 'ORIGINAL_ACCESSED', 'VERIFICATION',
    'SIGNATURE_REQUEST_CANCELLED', 'GUEST_LINK_OPENED'));
