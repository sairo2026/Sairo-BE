SET LOCAL lock_timeout = '3s';

-- Grants apply only to this version of the membership. Revocation, suspension
-- and subsequent reinstatement must never resurrect an old grant.
CREATE TABLE public.import_permission_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office(id) ON DELETE CASCADE,
    membership_id bigint NOT NULL REFERENCES public.office_membership(id) ON DELETE CASCADE,
    membership_version bigint NOT NULL,
    allowed boolean NOT NULL,
    actor_membership_id bigint NOT NULL REFERENCES public.office_membership(id),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (membership_id <> actor_membership_id)
);

CREATE INDEX ix_import_permission_latest
    ON public.import_permission_event (office_id, membership_id, id DESC);
