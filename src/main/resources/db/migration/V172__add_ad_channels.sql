CREATE TABLE ad_contact (
    office_id bigint PRIMARY KEY REFERENCES office(id),
    registered_phone varchar(30) NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    updated_by_membership_id bigint NOT NULL,
    updated_at timestamptz NOT NULL,
    FOREIGN KEY (updated_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE TABLE ad_channel (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    name varchar(50) NOT NULL,
    format varchar(10) NOT NULL CHECK (format IN ('FIELDS', 'LONG_TEXT', 'SHORT_TEXT')),
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE (office_id, name),
    UNIQUE (id, office_id)
);
