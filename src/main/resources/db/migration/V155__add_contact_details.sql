SET LOCAL lock_timeout = '3s';

ALTER TABLE customer_inquiry
    ADD COLUMN visit_method varchar(20)
        CHECK (visit_method IN ('CONTACT_FIRST', 'OCCUPANT_PRESENT', 'STAFF_ACCOMPANIED', 'ANYTIME'));
