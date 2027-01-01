-- Keep changed keys only. The office purge removes this history with the work records.
CREATE TABLE public.work_edit_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office(id),
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY')),
    target_id bigint NOT NULL CHECK (target_id > 0),
    version bigint NOT NULL CHECK (version > 0),
    actor_membership_id bigint NOT NULL,
    changed_fields text[] NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT fk_work_edit_actor FOREIGN KEY (actor_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id),
    CONSTRAINT uq_work_edit_version UNIQUE (office_id, target_type, target_id, version),
    CONSTRAINT ck_work_edit_fields CHECK (
        array_ndims(changed_fields) = 1 AND cardinality(changed_fields) BETWEEN 1 AND 23
        AND array_position(changed_fields, NULL) IS NULL
        AND changed_fields <@ CASE target_type
            WHEN 'CUSTOMER' THEN ARRAY[
                'name', 'managingMembershipId', 'phone', 'secondaryPhone', 'email', 'memo',
                'dataSource', 'dataPurpose', 'retentionUntil', 'processingBasis'
            ]::text[]
            WHEN 'PROPERTY' THEN ARRAY[
                'name', 'address', 'addressDetail', 'buildingName', 'managingMembershipId',
                'exclusiveAreaSqm', 'commonAreaSqm', 'supplyAreaSqm', 'landAreaSqm', 'grossFloorAreaSqm',
                'areaSource', 'areaSourceDate', 'moveInDate', 'moveInNegotiable', 'maintenanceFeeAmount',
                'maintenanceFeeItems', 'occupancyStatus', 'description', 'memo', 'referenceLeaseEndDate',
                'referenceLeaseEndSource', 'duplicateOverrideReason', 'registrationStage'
            ]::text[]
        END
    )
);
