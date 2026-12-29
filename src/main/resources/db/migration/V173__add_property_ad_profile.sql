CREATE TABLE property_ad_profile (
    property_id bigint PRIMARY KEY,
    office_id bigint NOT NULL,
    kind varchar(20) NOT NULL
        CHECK (kind IN ('LAND', 'DETACHED_HOUSE', 'MULTI_HOUSE', 'OTHER_BUILDING')),
    headline varchar(100) NOT NULL,
    body varchar(2000),
    location varchar(200) NOT NULL,
    lot_hidden_by_client boolean NOT NULL DEFAULT false,
    usage varchar(50),
    registry_note varchar(12) NOT NULL DEFAULT 'NONE'
        CHECK (registry_note IN ('NONE', 'UNREGISTERED', 'VIOLATION')),
    floor integer CHECK (floor BETWEEN -20 AND 200 AND floor <> 0),
    floor_band varchar(4) CHECK (floor_band IN ('LOW', 'MID', 'HIGH')),
    total_floors integer CHECK (total_floors BETWEEN 1 AND 200),
    approval_kind varchar(16)
        CHECK (approval_kind IN ('USE_APPROVAL', 'USE_INSPECTION', 'COMPLETION')),
    approval_date date,
    direction varchar(10) CHECK (direction IN ('EAST', 'WEST', 'SOUTH', 'NORTH', 'NORTH_EAST',
                                               'SOUTH_EAST', 'SOUTH_WEST', 'NORTH_WEST')),
    direction_basis varchar(13)
        CHECK (direction_basis IN ('LIVING_ROOM', 'MAIN_BEDROOM', 'MAIN_ENTRANCE')),
    rooms integer CHECK (rooms BETWEEN 0 AND 100),
    bathrooms integer CHECK (bathrooms BETWEEN 0 AND 100),
    immediate_move_in boolean NOT NULL DEFAULT false,
    parking_total integer CHECK (parking_total BETWEEN 0 AND 100000),
    parking_per_household numeric(5,2) CHECK (parking_per_household BETWEEN 0 AND 100),
    maintenance_type varchar(8) CHECK (maintenance_type IN ('NONE', 'FIXED', 'VARIABLE')),
    maintenance_items jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(maintenance_items) = 'object'),
    maintenance_unverified boolean NOT NULL DEFAULT false,
    version bigint NOT NULL DEFAULT 1,
    updated_by_membership_id bigint NOT NULL,
    updated_at timestamptz NOT NULL,
    FOREIGN KEY (property_id, office_id) REFERENCES property (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (updated_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);
