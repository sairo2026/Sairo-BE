-- 업무·고객·매물의 배정 이력과 공동 담당 대상을 새 표에만 쓴다. 기존 표는 바꾸지 않는다.
CREATE TABLE work_assignment_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'TASK')),
    target_id bigint NOT NULL,
    action varchar(10) NOT NULL CHECK (action IN ('ASSIGN', 'HANDOVER', 'RECALL', 'CLAIM', 'SHARE', 'UNSHARE')),
    from_membership_id bigint,
    to_membership_id bigint NOT NULL,
    origin_membership_id bigint,
    actor_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    FOREIGN KEY (from_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (to_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (origin_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (actor_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_work_assignment_event_target ON work_assignment_event (target_type, target_id, id DESC);

CREATE TABLE work_share (
    office_id bigint NOT NULL REFERENCES office(id),
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'TASK')),
    target_id bigint NOT NULL,
    membership_id bigint NOT NULL,
    shared_by_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (target_type, target_id, membership_id),
    FOREIGN KEY (membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (shared_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_work_share_office_member ON work_share (office_id, membership_id, target_type);
