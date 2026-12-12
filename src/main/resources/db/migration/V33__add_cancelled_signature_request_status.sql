-- A member can withdraw a guest signing link before it is used (for example, sent to the wrong address).
-- Withdrawn requests stay as history with status CANCELLED and their link stops working.
ALTER TABLE signature_requests DROP CONSTRAINT IF EXISTS signature_requests_status_check;
ALTER TABLE signature_requests ADD CONSTRAINT signature_requests_status_check
    CHECK (status IN ('PENDING', 'SIGNED', 'DECLINED', 'CANCELLED'));
