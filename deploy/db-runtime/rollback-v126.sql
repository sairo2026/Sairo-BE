\set ON_ERROR_STOP on
-- 반드시 psql -X -v ON_ERROR_STOP=1 -f 로 실행하고 종료 코드가 0인지 확인한 뒤에만 아래 3)과 4)의 파일 조작을 한다. 종료 코드가 0이 아니면 가드에 걸린 것이므로 파일을 건드리지 않는다.
-- V126을 되돌린다. 매물 상세 주소 검색 색인을 지우고 Flyway 126 이력과 권한 적용 표지(sairo-split-grants-through)를 같은 트랜잭션에서 125로 되돌린다. V125 상태는 유지되며 V125까지만 아는 앱이 그대로 동작한다.
-- 이력만 지우고 표지를 두면 적용 버전 125에 표지 126이 남아 deploy.sh의 권한 검사(db_split_coverage)와 재개 조건(db_split_can_resume_v115)이 실패해 재배포가 막힌다. 그래서 이 SQL이 둘을 함께 되돌린다.
-- 이 SQL은 Flyway 최대 버전 126, 실패 이력 없음, 표지 126 또는 125인 상태에서만 실행된다(분리 배포에서 126 이력 기록 뒤 색인 검증이 실패해 표지가 125에 남은 상태 포함). 그 밖이면 아무것도 바꾸지 않고 멈춘다.
-- 같은 이름의 relation이 property 표 위 색인이 아니면(다른 표의 동명 색인 포함) 지우지 않고 예외로 멈춘다.
-- V127 이상이 이미 적용됐다면 그 버전부터 역순으로 되돌린 뒤 실행한다.
-- V125에서 V126으로 올리다가 권한 적용 전에 중단되어 표지가 124 이하로 남은 부분 적용 상태에서는 이 SQL이 멈춘다. 그때는 V126 이미지의 split-apply.sh apply로 표지를 126까지 올린 뒤 이 SQL을 실행한다. 표지를 사람이 임의로 고치지 않는다.
-- 사전 빌드, 분리 배포의 표지 쓰기(mark-split.sql)와 같은 어드바이저리 락을 잡아 겹치지 않게 한다. 락을 3초 안에 못 잡으면 아무것도 바꾸지 않고 실패한다.
-- 새 앱(V126을 아는 이미지)이 떠 있는 동안 실행해도 앱 동작은 같고 동·호 검색만 느려진다. 그래도 이전 이미지로 먼저 되돌린 뒤 실행한다.
-- 순서: 1) V126 이미지의 split-apply.sh apply가 이미 성공했는지(표지 126) 확인한다. 2) 마이그레이션 계정으로 이 SQL을 실행한다.
-- 3) 서버의 배포 디렉터리에서 pending-split-schema 파일이 있으면 지운다(목표 126이 적혀 있어 V125 이미지의 재개 판정이 거부된다). 4) minimum-runtime-schema 파일을 125로 낮춘다. 하한이 이미지 적용 범위(125)보다 높으면 deploy.sh가 이력 검사보다 먼저 V125 이미지를 거부한다.
-- 5) V125 이미지를 배포한다. 표지가 이미 125라 split-apply.sh apply는 필요 없다. 3)과 4)는 파일 조작이라 이 SQL이 대신하지 않는다.
-- 이후 V126 이미지를 다시 배포하면 Flyway가 V126을 다시 적용하고(색인은 지연 설정이 켜져 있으면 build-v126.sql로 만든다) 권한 적용 단계가 표지를 126으로 올린다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
SELECT pg_advisory_xact_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));
LOCK TABLE public.flyway_schema_history IN SHARE ROW EXCLUSIVE MODE;
DO $$
BEGIN
    IF (SELECT max(version::int) FROM public.flyway_schema_history
        WHERE success AND version ~ '^[0-9]+$') IS DISTINCT FROM 126 THEN
        RAISE EXCEPTION 'V126 rollback refused: the highest applied Flyway version is not 126.';
    END IF;
    IF EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success) THEN
        RAISE EXCEPTION 'V126 rollback refused: the Flyway history has failed rows.';
    END IF;
    IF to_regclass('public.ix_property_address_detail_key_trgm') IS NOT NULL AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_index
        WHERE indexrelid = to_regclass('public.ix_property_address_detail_key_trgm')
          AND indrelid = 'public.property'::regclass
    ) THEN
        RAISE EXCEPTION 'V126 rollback refused: ix_property_address_detail_key_trgm is not an index on public.property.';
    END IF;
    IF coalesce(obj_description('public.flyway_schema_history'::regclass, 'pg_class'), '')
        NOT IN ('sairo-split-grants-through=126', 'sairo-split-grants-through=125') THEN
        RAISE EXCEPTION 'V126 rollback refused: the grants marker is not 125 or 126. Run split-apply.sh apply from the V126 image first.';
    END IF;
END
$$;
DROP INDEX IF EXISTS public.ix_property_address_detail_key_trgm;
DELETE FROM public.flyway_schema_history WHERE success AND version = '126';
COMMENT ON TABLE public.flyway_schema_history IS 'sairo-split-grants-through=125';
COMMIT;
