SET LOCAL lock_timeout = '3s';

CREATE TABLE office_record_scope (
    office_id bigint PRIMARY KEY REFERENCES office(id) ON DELETE CASCADE,
    staff_scope varchar(20) NOT NULL DEFAULT 'ALL' CHECK (staff_scope IN ('ALL', 'ASSIGNED_AND_SHARED')),
    changed_by_membership_id bigint NOT NULL,
    changed_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    FOREIGN KEY (changed_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

ALTER TABLE work_share ADD COLUMN can_edit boolean NOT NULL DEFAULT false;
