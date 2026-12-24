-- V123 구성원 법적 신분 열 3개의 실행 권한. office_membership은 V52에서 표 단위로 조회·추가·수정·삭제 권한을 받아 새 열도 같은 권한을 따르므로 권한을 넓히지 않고, 새 열에 닿는지만 확인한다.
BEGIN;
DO $$
DECLARE
    runtime_role text;
    column_name text;
BEGIN
    FOREACH runtime_role IN ARRAY ARRAY['sairo_member_runtime', 'sairo_operator_runtime'] LOOP
        FOREACH column_name IN ARRAY ARRAY['legal_identity', 'legal_identity_confirmed_by_membership_id',
                                           'legal_identity_confirmed_at'] LOOP
            IF NOT has_column_privilege(runtime_role, 'public.office_membership', column_name, 'SELECT')
               OR NOT has_column_privilege(runtime_role, 'public.office_membership', column_name, 'UPDATE') THEN
                RAISE EXCEPTION 'V123 column privilege missing: % on office_membership.%', runtime_role, column_name;
            END IF;
        END LOOP;
    END LOOP;
END
$$;
COMMIT;
