SET LOCAL lock_timeout = '3s';

ALTER TABLE customer_inquiry
    ADD COLUMN visit_method varchar(20)
        CHECK (visit_method IN ('CONTACT_FIRST', 'OCCUPANT_PRESENT', 'STAFF_ACCOMPANIED', 'ANYTIME'));

ALTER TABLE task
    ADD COLUMN task_kind varchar(20),
    ADD CONSTRAINT task_task_kind_check CHECK (task_kind IN ('RECONTACT')) NOT VALID;

ALTER TABLE customer_consultation
    ADD COLUMN contact_method varchar(20),
    ADD CONSTRAINT customer_consultation_contact_method_check
        CHECK (contact_method IN ('PHONE', 'SMS', 'MESSENGER', 'IN_PERSON')) NOT VALID;

ALTER TABLE customer_consultation_revision
    ADD COLUMN previous_contact_method varchar(20),
    ADD CONSTRAINT customer_consultation_revision_previous_contact_method_check
        CHECK (previous_contact_method IN ('PHONE', 'SMS', 'MESSENGER', 'IN_PERSON')) NOT VALID;

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        ALTER TABLE task VALIDATE CONSTRAINT task_task_kind_check;
        ALTER TABLE customer_consultation
            VALIDATE CONSTRAINT customer_consultation_contact_method_check;
        ALTER TABLE customer_consultation_revision
            VALIDATE CONSTRAINT customer_consultation_revision_previous_contact_method_check;
    END IF;
END;
$$;
