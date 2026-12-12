-- A member can withdraw a guest signing link before it is used (for example, sent to the wrong address).
-- Withdrawn requests stay as history with status CANCELLED and their link stops working.

-- Drop the existing status check whatever name Postgres gave it.
DO $$
DECLARE c RECORD;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint
             WHERE conrelid = 'signature_requests'::regclass AND contype = 'c'
               AND pg_get_constraintdef(oid) LIKE '%status%'
    LOOP
        EXECUTE format('ALTER TABLE signature_requests DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE signature_requests ADD CONSTRAINT signature_requests_status_check
    CHECK (status IN ('PENDING', 'SIGNED', 'DECLINED', 'CANCELLED'));
