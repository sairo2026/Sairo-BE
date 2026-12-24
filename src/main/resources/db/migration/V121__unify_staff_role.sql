UPDATE office_membership
SET role = 'AGENT',
    qualification_number = NULL,
    updated_at = now(),
    version = version + 1
WHERE role = 'DEPUTY';
